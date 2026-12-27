package com.flipsmart.api;

import com.google.gson.FieldNamingPolicy;
import com.flipsmart.FlipSmartConfig;
import com.flipsmart.api.dto.Dtos.AuthResult;
import com.flipsmart.api.dto.Dtos.DeviceAuthResponse;
import com.flipsmart.api.dto.Dtos.DeviceStatusResponse;
import com.flipsmart.api.dto.Dtos.EntitlementsResponse;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.AccessLevel;
import java.util.function.IntFunction;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Transport + auth/session core for the FlipSmart API.
 *
 * Owns the OkHttp client, Gson, config, the shared {@link ApiBackoffGate} and ALL
 * mutable authentication/session state (JWT, refresh token, premium/blocked flags,
 * callbacks, auth coalescing and the 401 re-auth retry). Endpoint groups in
 * {@code com.flipsmart.api.endpoints} are stateless and route every HTTP call
 * through this class.
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class ApiHttpTransport
{
	public static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
	private static final String PRODUCTION_API_URL = "https://api.flipsm.art";
	private static final String ACCESS_TOKEN_KEY = "access_token";
	private static final String REFRESH_TOKEN_KEY = "refresh_token";
	private static final String DEVICE_INFO = "RuneLite Plugin";
	private static final String HEADER_AUTHORIZATION = "Authorization";
	static final String HEADER_ECONOMY = "X-Economy";
	private static final String BEARER_PREFIX = "Bearer ";
	private static final int HTTP_SERVER_ERROR_THRESHOLD = 500;
	private static final int HTTP_TOO_MANY_REQUESTS = 429;

	@Getter
	private final OkHttpClient httpClient;
	@Getter
	private final Gson gson;
	private final FlipSmartConfig config;
	private final ApiBackoffGate backoffGate;

	// JWT token management — all access guarded by authLock
	private String jwtToken = null;
	private long tokenExpiry = 0;

	// Refresh token for persistent login (stored via config, but kept in memory for use)
	private String refreshToken = null;

	// Premium status (updated on login)
	private boolean isPremium = false;

	// RSN-level blocked status (updated on entitlements fetch)
	private boolean isRsnBlocked = false;

	@Setter
	private volatile boolean hardcoreWorld;

	// Lock for authentication to prevent concurrent auth attempts
	private final Object authLock = new Object();

	// Callback when authentication permanently fails (refresh token missing or rejected)
	@Setter
	private volatile Runnable onAuthFailure = null;

	// Callback when refresh token changes (for persistence to config)
	@Setter
	private volatile Consumer<String> onRefreshTokenChanged = null;

	// Coalesce concurrent authenticateAsync() calls into a single attempt
	private volatile CompletableFuture<Boolean> pendingAuthFuture = null;

	// Guards the re-login prompt so a burst of failed requests raises it once, not once per call
	private final AtomicBoolean authFailureNotified = new AtomicBoolean(false);

	public ApiHttpTransport(OkHttpClient httpClient, Gson gson, FlipSmartConfig config)
	{
		this(httpClient, gson, config, new ApiBackoffGate());
	}

	/** The API speaks snake_case, so DTO fields only need an annotation when the names really differ. */
	public static Gson snakeCase(Gson gson)
	{
		return gson.newBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create();
	}

	/**
	 * Deserialize a response body into a DTO using the transport's Gson. Centralizes
	 * the {@code gson.fromJson(body, T.class)} boilerplate that each endpoint group
	 * previously hand-rolled; behavior is identical to a direct Gson call (returns
	 * {@code null} for an empty/null body).
	 */
	public <T> T parse(String body, Class<T> type)
	{
		return gson.fromJson(body, type);
	}

	/**
	 * Get the API URL to use. Returns the configured override URL if set,
	 * otherwise returns the production URL.
	 */
	public String getApiUrl()
	{
		String configuredUrl = config.apiUrl();
		if (configuredUrl == null || configuredUrl.isEmpty())
		{
			return PRODUCTION_API_URL;
		}
		return configuredUrl;
	}

	/**
	 * URL-encode a value for use in query parameters.
	 * Handles RSNs with spaces and special characters.
	 */
	public static String urlEncode(String value)
	{
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	/**
	 * Thread-safe read of the JWT token.
	 */
	private String getJwtToken()
	{
		synchronized (authLock)
		{
			return jwtToken;
		}
	}

	/**
	 * Thread-safe compound check: token exists and is not expired.
	 */
	private boolean isTokenValid()
	{
		synchronized (authLock)
		{
			return jwtToken != null && System.currentTimeMillis() < tokenExpiry;
		}
	}

	/**
	 * Add Authorization header with Bearer token to a request builder.
	 */
	Request.Builder withAuthHeader(Request.Builder builder)
	{
		return withAuthHeader(builder, currentEconomy());
	}

	/** Economy is pinned by the caller so a request keeps the world it was made on across an auth wait or retry. */
	Request.Builder withAuthHeader(Request.Builder builder, String economy)
	{
		return builder.header(HEADER_AUTHORIZATION, BEARER_PREFIX + getJwtToken())
			.header(HEADER_ECONOMY, economy);
	}

	public String currentEconomy()
	{
		return hardcoreWorld ? "hardcore" : "main";
	}

	/**
	 * Execute an HTTP request asynchronously with automatic retry on 401
	 * This is the core method that handles all HTTP requests off the main threads
	 *
	 * @param request The request to execute
	 * @param responseHandler Function to process successful response body and return result
	 * @param errorHandler Consumer to handle errors
	 * @param retryOnAuth Whether to retry with re-authentication on 401
	 * @param <T> The return type
	 * @return CompletableFuture with the result
	 */
	public <T> CompletableFuture<T> executeAsync(Request request, Function<String, T> responseHandler,
												 Consumer<String> errorHandler, boolean retryOnAuth)
	{
		if (!backoffGate.allowRequest())
		{
			if (errorHandler != null)
			{
				errorHandler.accept("API backing off after repeated failures");
			}
			return CompletableFuture.completedFuture(null);
		}

		CompletableFuture<T> future = new CompletableFuture<>();

		httpClient.newCall(request).enqueue(new Callback()
		{
			@Override
			public void onFailure(Call call, IOException e)
			{
				backoffGate.recordFailure();
				log.debug("Request failed: {}", e.getMessage());
				if (errorHandler != null)
				{
					errorHandler.accept("Connection error: " + e.getMessage());
				}
				future.complete(null);
			}

			@Override
			public void onResponse(Call call, Response response) throws IOException
			{
				try (response)
				{
					if (response.code() == 401 && retryOnAuth)
					{
						// Token might have expired, try to re-authenticate
						log.debug("Received 401, attempting to re-authenticate");
						synchronized (authLock)
						{
							jwtToken = null;
						}

						authenticateAsync().thenAccept(authSuccess ->
						{
							if (Boolean.TRUE.equals(authSuccess))
							{
								// Rebuild request with new token
								String economy = request.header(HEADER_ECONOMY);
								Request retryRequest = withAuthHeader(request.newBuilder(),
									economy != null ? economy : currentEconomy())
									.build();

								// Retry without auth retry to prevent infinite loop
								executeAsync(retryRequest, responseHandler, errorHandler, false)
									.thenAccept(future::complete);
							}
							else
							{
								// Auth permanently failed - notify so UI can show login screen
								notifyAuthFailure();
								future.complete(null);
							}
						});
						return;
					}

					if (!response.isSuccessful())
					{
						if (response.code() >= HTTP_SERVER_ERROR_THRESHOLD || response.code() == HTTP_TOO_MANY_REQUESTS)
						{
							backoffGate.recordFailure();
						}
						log.debug("Request returned error: {}", response.code());
						if (errorHandler != null)
						{
							errorHandler.accept("Error " + response.code());
						}
						future.complete(null);
						return;
					}

					backoffGate.recordSuccess();
					future.complete(responseHandler.apply(readBody(response)));
				}
				catch (Exception e)
				{
					log.debug("Error processing response: {}", e.getMessage());
					future.complete(null);
				}
			}
		});

		return future;
	}

	/**
	 * Execute an authenticated request asynchronously
	 */
	public <T> CompletableFuture<T> executeAuthenticatedAsync(Request.Builder requestBuilder,
															  Function<String, T> responseHandler)
	{
		return executeAuthenticatedAsync(requestBuilder, responseHandler, null);
	}

	/**
	 * Execute an authenticated request asynchronously, forwarding non-2xx and
	 * connection errors to the given handler before the future completes with null.
	 */
	public <T> CompletableFuture<T> executeAuthenticatedAsync(Request.Builder requestBuilder,
															  Function<String, T> responseHandler,
															  Consumer<String> errorHandler)
	{
		String economy = currentEconomy();
		return ensureAuthenticatedAsync().thenCompose(authenticated ->
		{
			if (!authenticated)
			{
				log.debug("Failed to authenticate");
				return CompletableFuture.completedFuture(null);
			}

			Request request = withAuthHeader(requestBuilder, economy)
				.build();

			return executeAsync(request, responseHandler, errorHandler, true);
		});
	}

	/**
	 * Check if we have a valid JWT token, and refresh if needed (async)
	 */
	public CompletableFuture<Boolean> ensureAuthenticatedAsync()
	{
		// Check if we have a token and it's not expired
		if (isTokenValid())
		{
			return CompletableFuture.completedFuture(true);
		}

		// Token is missing or expired, authenticate. If that fails terminally,
		// surface it so the UI can prompt a re-login instead of failing silently.
		return authenticateAsync().thenApply(success ->
		{
			if (!success)
			{
				notifyAuthFailure();
			}
			return success;
		});
	}

	/**
	 * Authenticate with the API and obtain a JWT token.
	 * Re-authenticates with the stored refresh token; no stored-password fallback.
	 * Coalesces concurrent calls — if auth is already in progress, returns the pending future.
	 */
	private CompletableFuture<Boolean> authenticateAsync()
	{
		synchronized (authLock)
		{
			// Coalesce concurrent auth attempts — return pending future if auth is in progress
			if (pendingAuthFuture != null && !pendingAuthFuture.isDone())
			{
				return pendingAuthFuture;
			}

			CompletableFuture<Boolean> future = refreshAccessTokenAsync();
			pendingAuthFuture = future;
			// Clear reference when done to allow future auth attempts
			future.whenComplete((result, ex) -> {
				synchronized (authLock)
				{
					if (pendingAuthFuture == future)
					{
						pendingAuthFuture = null;
					}
				}
			});
			return future;
		}
	}

	/**
	 * Login with email and password (async)
	 * @return CompletableFuture with AuthResult containing success status and message
	 */
	public CompletableFuture<AuthResult> loginAsync(String email, String password)
	{
		// Request refresh token for persistent plugin login
		return submitCredentials("/auth/login?include_refresh=true&device_info=" + DEVICE_INFO, email, password, 1, code ->
		{
			switch (code)
			{
				case 401:
					return "Incorrect email or password";
				case 404:
					return "Account not found. Please sign up first.";
				default:
					return "Login failed (error " + code + ")";
			}
		}, tokenResponse ->
		{
			processTokenResponse(tokenResponse);
			return "Login successful!";
		});
	}

	/** Shared by login and signup: {@code onStatus} words a refusal, {@code onSuccess} stores the tokens and words the welcome. */
	private CompletableFuture<AuthResult> submitCredentials(String path, String email, String password,
		int minPasswordLength, IntFunction<String> onStatus, Function<JsonObject, String> onSuccess)
	{
		String invalid = null;
		if (email == null || email.isEmpty())
		{
			invalid = "Please enter your email address";
		}
		else if (password == null || password.isEmpty())
		{
			invalid = "Please enter your password";
		}
		else if (password.length() < minPasswordLength)
		{
			invalid = "Password must be at least " + minPasswordLength + " characters";
		}
		if (invalid != null)
		{
			return CompletableFuture.completedFuture(new AuthResult(false, invalid));
		}

		JsonObject body = new JsonObject();
		body.addProperty("email", email);
		body.addProperty("password", password);
		return send(jsonPost(path, body.toString()),
			code -> new AuthResult(false, onStatus.apply(code)),
			tokenResponse -> new AuthResult(true, onSuccess.apply(tokenResponse)),
			error ->
			{
				log.error("Failed to authenticate with API: {}", error);
				return new AuthResult(false, error);
			});
	}

	private Request jsonPost(String path, String body)
	{
		return new Request.Builder().url(getApiUrl() + path).post(RequestBody.create(JSON, body)).build();
	}

	/**
	 * Send a request that carries no bearer token, outside the backoff gate and the 401 retry.
	 * The future always completes: {@code onStatus} handles a non-2xx code, {@code onFailure} a
	 * dropped connection or a response {@code onBody} could not process.
	 */
	private <T> CompletableFuture<T> send(Request request, IntFunction<T> onStatus,
		Function<JsonObject, T> onBody, Function<String, T> onFailure)
	{
		CompletableFuture<T> future = new CompletableFuture<>();
		httpClient.newCall(request).enqueue(new Callback()
		{
			@Override
			public void onFailure(Call call, IOException e)
			{
				log.debug("{} failed: {}", request.url().encodedPath(), e.getMessage());
				future.complete(onFailure.apply("Connection error: " + e.getMessage()));
			}

			@Override
			public void onResponse(Call call, Response response)
			{
				try (response)
				{
					future.complete(response.isSuccessful()
						? onBody.apply(gson.fromJson(readBody(response), JsonObject.class))
						: onStatus.apply(response.code()));
				}
				catch (Exception e)
				{
					log.error("Error processing {} response: {}", request.url().encodedPath(), e.getMessage());
					future.complete(onFailure.apply("Error processing response"));
				}
			}
		});
		return future;
	}

	private static String readBody(Response response) throws IOException
	{
		okhttp3.ResponseBody body = response.body();
		return body != null ? body.string() : "";
	}

	/**
	 * Process token response and store access token, refresh token, and premium status.
	 * Used by both login and refresh token flows to avoid code duplication.
	 *
	 * @param tokenResponse The JSON response containing access_token, optional refresh_token, and is_premium
	 */
	private void processTokenResponse(JsonObject tokenResponse)
	{
		String newRefreshToken = null;
		synchronized (authLock)
		{
			setAuthToken(tokenResponse.get(ACCESS_TOKEN_KEY).getAsString());

			// Store refresh token if provided (for persistent login / token rotation)
			if (tokenResponse.has(REFRESH_TOKEN_KEY) && !tokenResponse.get(REFRESH_TOKEN_KEY).isJsonNull())
			{
				newRefreshToken = tokenResponse.get(REFRESH_TOKEN_KEY).getAsString();
				refreshToken = newRefreshToken;
			}

			// Premium is intentionally NOT sourced from the token here. The token's is_premium
			// is USER-level (true if the user holds premium on ANY rsn or web), but plugin
			// gating — slots, focus, Auto, the free cap — is PER-RSN. Sourcing it from the token
			// wrongly treats a user with web/other-rsn premium as premium on a free rsn. Premium
			// is sourced solely from the flip-finder payload (subscription.tier), which is per-rsn.
		}

		// A fresh token means any prior terminal failure is resolved; re-arm the prompt.
		authFailureNotified.set(false);

		// Notify outside of lock to avoid potential deadlocks
		if (newRefreshToken != null && onRefreshTokenChanged != null)
		{
			onRefreshTokenChanged.accept(newRefreshToken);
		}
	}

	/**
	 * Synchronous login wrapper for backward compatibility
	 * Note: This should only be called from background threads
	 */
	public AuthResult login(String email, String password)
	{
		return awaitAuth("Login", loginAsync(email, password));
	}

	/**
	 * Block on an async auth call, turning any failure into a failed {@link AuthResult}.
	 * {@code label} names the operation in both the log line and the returned message.
	 */
	private static AuthResult awaitAuth(String label, CompletableFuture<AuthResult> call)
	{
		try
		{
			return call.get();
		}
		catch (Exception e)
		{
			log.error("{} failed: {}", label, e.getMessage());
			return new AuthResult(false, label + " failed: " + e.getMessage());
		}
	}

	/**
	 * Exchange a refresh token for new access and refresh tokens.
	 * This is used for persistent login without storing passwords.
	 *
	 * @return CompletableFuture with true if refresh succeeded, false otherwise
	 */
	public CompletableFuture<Boolean> refreshAccessTokenAsync()
	{
		String currentRefreshToken = getRefreshToken();
		if (currentRefreshToken == null || currentRefreshToken.isEmpty())
		{
			return CompletableFuture.completedFuture(false);
		}

		JsonObject body = new JsonObject();
		body.addProperty(REFRESH_TOKEN_KEY, currentRefreshToken);
		return send(jsonPost("/auth/refresh?device_info=" + DEVICE_INFO, body.toString()), code ->
		{
			log.debug("Refresh token rejected (status {})", code);
			// Only clear the refresh token on 401 (explicitly rejected).
			// Server errors (5xx) are transient — the token may still be valid.
			if (code == 401)
			{
				setRefreshToken(null);
			}
			return false;
		}, tokenResponse ->
		{
			processTokenResponse(tokenResponse);
			return true;
		}, error -> false);
	}

	/**
	 * Set the refresh token directly (used when loading from config).
	 * @param token The refresh token
	 */
	public void setRefreshToken(String token)
	{
		synchronized (authLock)
		{
			this.refreshToken = token;
		}
	}

	/**
	 * Get the current refresh token (for saving to config).
	 * @return The refresh token, or null if not set
	 */
	public String getRefreshToken()
	{
		synchronized (authLock)
		{
			return refreshToken;
		}
	}

	/**
	 * Sign up a new account with email and password (async)
	 * @return CompletableFuture with AuthResult containing success status and message
	 */
	public CompletableFuture<AuthResult> signupAsync(String email, String password)
	{
		return submitCredentials("/auth/signup", email, password, 6,
			code -> code == 400 ? "Email already registered. Please login instead." : "Sign up failed (error " + code + ")",
			tokenResponse ->
			{
				setAuthToken(tokenResponse.get(ACCESS_TOKEN_KEY).getAsString());
				return "Account created successfully!";
			});
	}

	/**
	 * Synchronous signup wrapper for backward compatibility
	 * Note: This should only be called from background threads
	 */
	public AuthResult signup(String email, String password)
	{
		return awaitAuth("Signup", signupAsync(email, password));
	}

	/**
	 * Check if currently authenticated
	 */
	public boolean isAuthenticated()
	{
		return isTokenValid();
	}

	/**
	 * Check if the current user has premium status
	 */
	public boolean isPremium()
	{
		synchronized (authLock)
		{
			return isPremium;
		}
	}

	/**
	 * Set the premium status (called when flip-finder response is received)
	 */
	public void setPremium(boolean premium)
	{
		synchronized (authLock)
		{
			this.isPremium = premium;
		}
	}

	/**
	 * Check if the current RSN is blocked (3rd+ account without premium)
	 */
	public boolean isRsnBlocked()
	{
		synchronized (authLock)
		{
			return isRsnBlocked;
		}
	}

	/**
	 * Clear the current authentication tokens (access and refresh)
	 */
	public void clearAuth()
	{
		synchronized (authLock)
		{
			jwtToken = null;
			tokenExpiry = 0;
			refreshToken = null;
			// Default to true during logout to avoid briefly blocking
			// recommendations before the next entitlement check resolves
			isPremium = true;
			isRsnBlocked = false;
		}
		// Re-arm the prompt so a fresh failure on the next login isn't suppressed
		// by a stale flag from before this logout.
		authFailureNotified.set(false);
	}


	/**
	 * Notify that authentication has permanently failed
	 */
	private void notifyAuthFailure()
	{
		boolean recoverable;
		synchronized (authLock)
		{
			recoverable = refreshToken != null && !refreshToken.isEmpty();
		}
		// A retained refresh token means the failure is transient (e.g. a 5xx) and the
		// next attempt can recover on its own — don't prompt. Only when no credential
		// remains is the session truly dead. compareAndSet keeps it to one prompt until
		// the next successful auth resets the flag.
		if (recoverable || !authFailureNotified.compareAndSet(false, true))
		{
			return;
		}
		log.warn("FlipSmart session expired and could not be renewed; prompting re-login");
		Runnable callback = onAuthFailure;
		if (callback != null)
		{
			callback.run();
		}
	}

	/**
	 * Fetch user entitlements from the API to check premium status and RSN-level access.
	 * Call this when the player logs into the game.
	 *
	 * @param rsn The player's RuneScape Name (optional, for RSN-level entitlement checks)
	 */
	public CompletableFuture<Boolean> fetchEntitlementsAsync(String rsn)
	{
		if (!isTokenValid())
		{
			return CompletableFuture.completedFuture(false);
		}

		String url = String.format("%s/auth/entitlements", getApiUrl());
		if (rsn != null && !rsn.isEmpty())
		{
			url += "?rsn=" + urlEncode(rsn);
		}

		Request request = withAuthHeader(new Request.Builder()
			.url(url))
			.get()
			.build();

		return executeAsync(request, responseBody -> {
			try
			{
				applyEntitlements(EntitlementsResponse.fromJson(gson, responseBody));
				return isPremium();
			}
			catch (Exception e)
			{
				log.error("Error parsing entitlements response", e);
				return isPremium();
			}
		}, error -> {
			log.warn("Failed to fetch entitlements: {}", error);
		}, true);
	}

	/**
	 * Apply an entitlements snapshot to local state. Only RSN-blocked status is
	 * taken from here — premium is sourced exclusively from the flip-finder
	 * payload ({@code subscription.tier}). The snapshot carries premium nested
	 * under {@code rsn_entitlement}, and re-sourcing it here historically
	 * downgraded premium players to the free slot tier (see
	 * {@code EntitlementsResponseTest}).
	 */
	void applyEntitlements(EntitlementsResponse entitlements)
	{
		if (entitlements == null)
		{
			return;
		}

		boolean rsnBlocked = entitlements.isRsnBlocked();
		synchronized (authLock)
		{
			isRsnBlocked = rsnBlocked;
		}
		log.debug("Fetched entitlements - rsnBlocked: {}", rsnBlocked);
	}

	// ============================================================================
	// Device Authorization Flow (Discord Login for Desktop Plugin)
	// ============================================================================

	/**
	 * Start the device authorization flow for Discord login.
	 * Returns a device code and verification URL that the user should open in their browser.
	 *
	 * @return CompletableFuture with DeviceAuthResponse containing device_code and verification_url
	 */
	public CompletableFuture<DeviceAuthResponse> startDeviceAuthAsync()
	{
		return send(jsonPost("/auth/device/start", ""), code ->
		{
			log.error("Device auth start failed: {}", code);
			return null;
		}, json ->
		{
			DeviceAuthResponse authResponse = new DeviceAuthResponse();
			authResponse.setDeviceCode(json.get("device_code").getAsString());
			authResponse.setVerificationUrl(json.get("verification_url").getAsString());
			authResponse.setExpiresIn(json.get("expires_in").getAsInt());
			authResponse.setPollInterval(json.get("poll_interval").getAsInt());
			return authResponse;
		}, error ->
		{
			log.error("Failed to start device auth: {}", error);
			return null;
		});
	}

	/**
	 * Poll the device authorization status to check if the user has completed Discord OAuth.
	 *
	 * @param deviceCode The device code from startDeviceAuthAsync
	 * @return CompletableFuture with DeviceStatusResponse
	 */
	public CompletableFuture<DeviceStatusResponse> pollDeviceStatusAsync(String deviceCode)
	{
		Request request = new Request.Builder().url(getApiUrl() + "/auth/device/status?code=" + deviceCode).get().build();
		return send(request, code ->
		{
			if (code != 404)
			{
				log.debug("Device status poll error: {}", code);
				return null;
			}
			// Device code not found - treat as expired
			DeviceStatusResponse expired = new DeviceStatusResponse();
			expired.setStatus("expired");
			return expired;
		}, json ->
		{
			DeviceStatusResponse statusResponse = new DeviceStatusResponse();
			statusResponse.setStatus(json.get("status").getAsString());
			if ("authorized".equals(statusResponse.getStatus()) && json.has(ACCESS_TOKEN_KEY))
			{
				statusResponse.setAccessToken(json.get(ACCESS_TOKEN_KEY).getAsString());
				if (json.has(REFRESH_TOKEN_KEY))
				{
					statusResponse.setRefreshToken(json.get(REFRESH_TOKEN_KEY).getAsString());
				}
			}
			return statusResponse;
		}, error -> null);
	}

	/**
	 * Set the JWT token directly
	 * @param token The JWT access token
	 */
	public void setAuthToken(String token)
	{
		synchronized (authLock)
		{
			this.jwtToken = token;
			// JWT tokens from this API expire in 7 days, but we'll check earlier
			this.tokenExpiry = System.currentTimeMillis() + (6 * 24 * 60 * 60 * 1000L);
		}
	}

	/**
	 * Update the user's RuneScape Name on the server (async).
	 *
	 * @return future completing true only when the server confirmed the update
	 */
	public CompletableFuture<Boolean> updateRSN(String rsn, String accountType)
	{
		if (rsn == null || rsn.isEmpty())
		{
			return CompletableFuture.completedFuture(false);
		}

		String apiUrl = getApiUrl();
		String url = String.format("%s/auth/rsn?rsn=%s", apiUrl, urlEncode(rsn));
		if (accountType != null && !accountType.isEmpty())
		{
			url += "&account_type=" + urlEncode(accountType);
		}

		Request.Builder requestBuilder = new Request.Builder()
			.url(url)
			.put(RequestBody.create(JSON, ""));

		return executeAuthenticatedAsync(requestBuilder, jsonData ->
		{
			log.debug("Successfully updated RSN to: {}", rsn);
			return true;
		}).exceptionally(e ->
		{
			log.debug("Failed to update RSN: {}", e.getMessage());
			return false;
		});
	}
}
