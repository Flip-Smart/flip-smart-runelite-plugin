package com.flipsmart.api.endpoints;

import com.flipsmart.FlipSmartApiClient;
import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.dto.Dtos.ActiveFlipsResponse;
import com.flipsmart.api.dto.Dtos.BankItem;
import com.flipsmart.api.dto.Dtos.BankItemId;
import com.flipsmart.api.dto.Dtos.BankSnapshotResponse;
import com.flipsmart.api.dto.Dtos.BankSnapshotResult;
import com.flipsmart.api.dto.Dtos.BlocklistsResponse;
import com.flipsmart.api.dto.Dtos.CompletedFlipsResponse;
import com.flipsmart.api.dto.Dtos.FavoritesResponse;
import com.flipsmart.api.dto.Dtos.FlipAdjustmentRequest;
import com.flipsmart.api.dto.Dtos.FlipAdjustmentResponse;
import com.flipsmart.api.dto.Dtos.FlipFinderResponse;
import com.flipsmart.api.dto.Dtos.FlipStatisticsResponse;
import com.flipsmart.api.dto.Dtos.HistoryBackfillEntry;
import com.flipsmart.api.dto.Dtos.OfferAdviceBatchResponse;
import com.flipsmart.api.dto.Dtos.OfferAdviceRequest;
import com.flipsmart.api.dto.Dtos.PriceTargetResponse;
import com.flipsmart.api.dto.Dtos.ReadjustmentRequest;
import com.flipsmart.api.dto.Dtos.ReadjustmentResponse;
import com.flipsmart.api.dto.Dtos.PluginSyncResponse;
import com.flipsmart.api.dto.Dtos.SellPriceCheckRequest;
import com.flipsmart.api.dto.Dtos.SellPriceCheckResponse;
import com.flipsmart.api.dto.Dtos.TransactionRequest;
import com.flipsmart.api.dto.Dtos.WikiPrice;
import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.domain.flip.FlipAnalysis;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.RequestBody;
import static com.flipsmart.api.ApiHttpTransport.JSON;
import static com.flipsmart.api.ApiHttpTransport.urlEncode;

/**
 * The API endpoint surface, grouped into one container.
 *
 * <p>Each group was a separate file paying for its own package declaration and
 * import block, which the plugin-hub token budget counts. Nesting them removes
 * that overhead. Groups stay {@code public static} so call sites can import them
 * directly and construction is unchanged.
 */
@Slf4j
public final class Endpoints
{
	private static final String JSON_KEY_ITEM_ID = "item_id";
	private static final String JSON_KEY_RSN = "rsn";

	private Endpoints()
	{
	}

	private static String rsnParam(String separator, String rsn)
	{
		return rsn == null || rsn.isEmpty() ? "" : separator + "rsn=" + urlEncode(rsn);
	}

	/** What every group shares. Members stay package-private so the client's delegates do not expose them. */
	abstract static class EndpointGroup
	{
		final ApiHttpTransport transport;
		final Gson gson;

		EndpointGroup(ApiHttpTransport transport)
		{
			this.transport = transport;
			this.gson = transport.getGson();
		}

		Request.Builder request(String path)
		{
			return new Request.Builder().url(transport.getApiUrl() + path);
		}

		Request.Builder post(String path, Object body)
		{
			return request(path).post(RequestBody.create(JSON, body.toString()));
		}

		<T> CompletableFuture<T> fetch(Request.Builder request, Class<T> type)
		{
			return transport.executeAuthenticatedAsync(request, json -> transport.parse(json, type));
		}

		/** True once the server accepts the request, null if it refuses, false if the call itself blew up. */
		CompletableFuture<Boolean> confirm(Request.Builder request, String action)
		{
			return transport.executeAuthenticatedAsync(request, json -> true).exceptionally(e ->
			{
				log.debug("Failed to {}: {}", action, e.getMessage());
				return false;
			});
		}
	}

	/**
	 * Active-flip lifecycle, completed-flip and flip-statistics endpoints.
	 */
	public static class ActiveFlipEndpoints extends EndpointGroup
	{
		public ActiveFlipEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		/**
		 * Fetch active flips from the API asynchronously
		 * @param rsn Optional RSN to filter by (for multi-account support)
		 */
		public CompletableFuture<ActiveFlipsResponse> getActiveFlipsAsync(String rsn)
		{
			return getScoped("/transactions/active-flips", "", rsn, ActiveFlipsResponse.class);
		}

		/**
		 * GET {@code path}, optionally scoped to a single RSN, decoding the body into
		 * {@code type}. {@code query} is the leading query string without the rsn pair
		 * ("?limit=50", or empty when the path takes no other parameters).
		 */
		private <T> CompletableFuture<T> getScoped(String path, String query, String rsn, Class<T> type)
		{
			return fetch(request(path + query + rsnParam(query.isEmpty() ? "?" : "&", rsn)), type);
		}

		/**
		 * Dismiss an active flip asynchronously with RSN support
		 */
		public CompletableFuture<Boolean> dismissActiveFlipAsync(int itemId, String rsn)
		{
			return dismiss(itemId, rsnParam("?", rsn));
		}

		public CompletableFuture<Boolean> dismissPendingBuyAsync(int itemId, String rsn)
		{
			return dismiss(itemId, "?pending_only=true" + rsnParam("&", rsn));
		}

		private CompletableFuture<Boolean> dismiss(int itemId, String query)
		{
			return confirm(request("/transactions/active-flips/" + itemId + query).delete(), "dismiss active flip");
		}

		/**
		 * Clean up stale active flips that are no longer being tracked.
		 */
		public CompletableFuture<Boolean> cleanupStaleFlipsAsync(Set<Integer> activeItemIds, String rsn)
		{
			JsonObject requestBody = new JsonObject();
			requestBody.add("active_item_ids", gson.toJsonTree(activeItemIds));

			return confirm(post("/transactions/active-flips/cleanup" + rsnParam("?", rsn), requestBody), "clean up stale flips");
		}

		/**
		 * Sync the filled quantity for an active flip when the plugin detects a mismatch.
		 */
		public CompletableFuture<Boolean> syncActiveFlipAsync(int itemId, String itemName, int filledQuantity,
				int orderQuantity, long pricePerItem, String rsn)
		{
			JsonObject requestBody = new JsonObject();
			requestBody.addProperty(JSON_KEY_ITEM_ID, itemId);
			requestBody.addProperty("filled_quantity", filledQuantity);
			requestBody.addProperty("order_quantity", orderQuantity);
			requestBody.addProperty("price_per_item", pricePerItem);
			requestBody.addProperty(JSON_KEY_RSN, rsn);

			Request.Builder requestBuilder = post("/transactions/active-flips/sync", requestBody);

			return transport.executeAuthenticatedAsync(requestBuilder, jsonData ->
			{
				JsonObject responseObj = gson.fromJson(jsonData, JsonObject.class);
				int previousQty = responseObj.has("previous_quantity") ? responseObj.get("previous_quantity").getAsInt() : 0;
				int newQty = responseObj.has("new_quantity") ? responseObj.get("new_quantity").getAsInt() : 0;
				if (previousQty != newQty)
				{
					log.debug("Synced active flip for {} ({}): {} -> {} items",
						itemName, itemId, previousQty, newQty);
				}
				return true;
			}).exceptionally(e ->
			{
				log.warn("Failed to sync active flip for {}: {}", itemId, e.getMessage());
				return false;
			});
		}

		/**
		 * Mark an active flip as in the 'sell' phase.
		 * Called when a sell order is placed for an item.
		 */
		public CompletableFuture<Boolean> markActiveFlipSellingAsync(int itemId, String rsn)
		{
			return confirm(post(
				String.format("/transactions/active-flips/%d/mark-selling?rsn=%s", itemId, urlEncode(rsn)), ""), "mark active flip as selling");
		}

		/**
		 * Fetch completed flips from the API asynchronously
		 */
		public CompletableFuture<CompletedFlipsResponse> getCompletedFlipsAsync(int limit, String rsn)
		{
			return getScoped("/flips/completed", "?limit=" + limit, rsn, CompletedFlipsResponse.class);
		}

		/**
		 * Fetch aggregate flip statistics from the API.
		 */
		public CompletableFuture<FlipStatisticsResponse> getFlipStatisticsAsync(int days, String rsn)
		{
			return getScoped("/flips/statistics", "?days=" + days, rsn, FlipStatisticsResponse.class);
		}
	}

	public static class ActiveFlipsSnapshotEndpoints extends EndpointGroup
	{
		public ActiveFlipsSnapshotEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		public CompletableFuture<Boolean> pushActiveFlipsSnapshotAsync(String rsn, List<ActiveFlip> flips)
		{
			JsonObject body = new JsonObject();
			body.addProperty(JSON_KEY_RSN, rsn);
			body.addProperty("captured_at", Instant.now().toString());
			// ActiveFlip carries @SerializedName on every field, so it serialises
			// straight into the snake_case shape the backend expects.
			body.add("flips", gson.toJsonTree(flips));

			return confirm(post("/plugin/active-flips-snapshot", body), "push active flips snapshot");
		}
	}

	/**
	 * Bank snapshot creation endpoint.
	 */
	public static class BankSnapshotEndpoints extends EndpointGroup
	{
		private static final String RATE_LIMIT_ERROR = "Error 429";

		public BankSnapshotEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		/**
		 * Create a bank snapshot with bank items, equipped gear, inventory, and GE offers.
		 * The server enforces its own rate limit, answering 429 when a snapshot was
		 * already taken inside the window; that outcome is reported via
		 * {@link BankSnapshotResult#isRateLimited()}.
		 *
		 * Bank items carry plugin-supplied prices; backend re-prices them when zero
		 * or when they're a known charged variant. Inventory and gear items are
		 * priced server-side, so only item_id + quantity are sent.
		 */
		public CompletableFuture<BankSnapshotResult> createBankSnapshotAsync(
			String rsn,
			List<BankItem> items,
			List<BankItemId> inventoryItems,
			List<BankItemId> gearItems,
			long geOffersValue)
		{
			JsonObject requestBody = new JsonObject();
			requestBody.addProperty(JSON_KEY_RSN, rsn);
			requestBody.addProperty("ge_offers_value", geOffersValue);

			requestBody.add("items", gson.toJsonTree(items));
			requestBody.add("inventory_items", gson.toJsonTree(inventoryItems));
			requestBody.add("gear_items", gson.toJsonTree(gearItems));

			Request.Builder requestBuilder = post("/bank/snapshot", requestBody);

			// The error handler runs before the future completes with null, so the
			// flag is visible to the thenApply below.
			AtomicBoolean rateLimited = new AtomicBoolean(false);
			return transport.executeAuthenticatedAsync(requestBuilder,
				jsonData -> transport.parse(jsonData, BankSnapshotResponse.class),
				error -> rateLimited.set(RATE_LIMIT_ERROR.equals(error)))
				.thenApply(response ->
				{
					if (response != null)
					{
						return BankSnapshotResult.success(response);
					}
					return rateLimited.get() ? BankSnapshotResult.rateLimitedResult() : BankSnapshotResult.failure();
				});
		}
	}

	/**
	 * Blocklist read and item-add endpoints.
	 */
	public static class BlocklistEndpoints extends EndpointGroup
	{
		public BlocklistEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		/**
		 * Fetch user's blocklists from the API asynchronously.
		 * Blocklists are used to hide specific items from flip recommendations.
		 */
		public CompletableFuture<BlocklistsResponse> getBlocklistsAsync()
		{
			return fetch(request("/blocklists"), BlocklistsResponse.class);
		}

		/**
		 * Add an item to a blocklist asynchronously.
		 * Blocked items will be excluded from flip recommendations.
		 */
		public CompletableFuture<Boolean> addItemToBlocklistAsync(int blocklistId, int itemId)
		{
			JsonObject jsonBody = new JsonObject();
			jsonBody.addProperty(JSON_KEY_ITEM_ID, itemId);
			return confirm(post(String.format("/blocklists/%d/items", blocklistId), jsonBody), "add item to blocklist");
		}
	}

	/**
	 * Favorites endpoints: list the enriched favorites, and star/un-star an item.
	 * Toggles are idempotent server-side, so callers may re-issue them safely.
	 */
	public static class FavoritesEndpoints extends EndpointGroup
	{
		public FavoritesEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		private static final String PATH = "/plugin/favorites";

		public CompletableFuture<FavoritesResponse> getFavoritesAsync()
		{
			return fetch(request(PATH), FavoritesResponse.class);
		}

		public CompletableFuture<Boolean> addFavoriteAsync(int itemId)
		{
			return confirm(post(PATH + "/" + itemId, "{}"), "add favorite");
		}

		public CompletableFuture<Boolean> removeFavoriteAsync(int itemId)
		{
			return confirm(request(PATH + "/" + itemId).delete(), "remove favorite");
		}
	}

	/**
	 * Item analysis, flip recommendations and flip-adjustment endpoints.
	 * Analysis responses are cached for CACHE_DURATION_MS. The Active Flips cards read their
	 * live prices from here, so they invalidate per item before refetching rather than wait
	 * out this TTL.
	 */
	public static class FlipsEndpoints extends EndpointGroup
	{
		static final long CACHE_DURATION_MS = 900_000;

		private final LongSupplier clock;

		// Cache to avoid spamming the API
		private final Map<Integer, CachedAnalysis> analysisCache = new ConcurrentHashMap<>();
		private final Map<Integer, CompletableFuture<FlipAnalysis>> inFlightAnalysis = new ConcurrentHashMap<>();

		public FlipsEndpoints(ApiHttpTransport transport)
		{
			this(transport, System::currentTimeMillis);
		}

		FlipsEndpoints(ApiHttpTransport transport, LongSupplier clock)
		{
			super(transport);
			this.clock = clock;
		}

		/**
		 * Fetch item analysis from the API asynchronously. Served from the per-item
		 * cache while fresh; concurrent requests for the same item share one call.
		 */
		public CompletableFuture<FlipAnalysis> getItemAnalysisAsync(int itemId)
		{
			CachedAnalysis cached = analysisCache.get(itemId);
			if (cached != null && !cached.isExpired(clock.getAsLong()))
			{
				return CompletableFuture.completedFuture(cached.analysis);
			}

			CompletableFuture<FlipAnalysis> future = inFlightAnalysis.computeIfAbsent(itemId, this::fetchItemAnalysis);
			future.whenComplete((analysis, error) -> inFlightAnalysis.remove(itemId, future));
			return future;
		}

		private CompletableFuture<FlipAnalysis> fetchItemAnalysis(int itemId)
		{
			Request.Builder requestBuilder =
				request(String.format("/analysis/%d?timeframe=1h", itemId)).get();

			String economy = transport.currentEconomy();
			return transport.executeAuthenticatedAsync(requestBuilder, jsonData ->
			{
				if (!java.util.Objects.equals(economy, transport.currentEconomy()))
				{
					return null;
				}
				FlipAnalysis analysis = transport.parse(jsonData, FlipAnalysis.class);
				if (analysis != null)
				{
					long now = clock.getAsLong();
					analysisCache.values().removeIf(entry -> entry.isExpired(now));
					analysisCache.put(itemId, new CachedAnalysis(analysis, now));
				}
				return analysis;
			});
		}

		/**
		 * Fetch flip recommendations from the API asynchronously.
		 */
		public CompletableFuture<FlipFinderResponse> getFlipRecommendationsAsync(
			Long cashStack, String flipStyle, int limit, Integer randomSeed, String timeframe, String rsn,
			Integer filledSlots, boolean isMembersWorld, int minProfit, int minVolume, boolean favoritesOnly)
		{
			StringBuilder urlBuilder = new StringBuilder(128);
			urlBuilder.append(String.format("/flip-finder?limit=%d&flip_style=%s", limit, flipStyle));
			appendSharedQueryParams(urlBuilder, cashStack, randomSeed, timeframe, rsn, filledSlots, isMembersWorld);
			appendFilterParams(urlBuilder, minProfit, minVolume);
			appendFavoritesOnly(urlBuilder, favoritesOnly);

			return fetch(request(urlBuilder.toString()), FlipFinderResponse.class);
		}

		/**
		 * Query parameters shared by {@link #getFlipRecommendationsAsync} and
		 * {@link #getPluginSyncAsync} — the two callers differ only in path and
		 * response type, so keep the param-building in one place to avoid drift.
		 */
		private void appendSharedQueryParams(StringBuilder urlBuilder, Long cashStack, Integer randomSeed,
			String timeframe, String rsn, Integer filledSlots, boolean isMembersWorld)
		{
			if (cashStack != null)
			{
				urlBuilder.append(String.format("&cash_stack=%d", cashStack));
			}

			if (randomSeed != null)
			{
				urlBuilder.append(String.format("&random_seed=%d", randomSeed));
			}

			if (timeframe != null)
			{
				urlBuilder.append(String.format("&timeframe=%s", timeframe));
			}

			urlBuilder.append(rsnParam("&", rsn));

			if (filledSlots != null)
			{
				urlBuilder.append(String.format("&filled_slots=%d", filledSlots));
			}

			if (!isMembersWorld)
			{
				urlBuilder.append("&is_members_world=false");
			}
		}

		/**
		 * Append the user's Min Profit / Min Volume filters so the backend selects the pool
		 * from the full item universe under these thresholds. Omitted when unset (≤ 0) so
		 * default-config requests keep the same URL — and cache key — as before.
		 */
		static void appendFilterParams(StringBuilder urlBuilder, int minProfit, int minVolume)
		{
			if (minProfit > 0)
			{
				urlBuilder.append(String.format("&min_profit=%d", minProfit));
			}
			if (minVolume > 0)
			{
				urlBuilder.append(String.format("&min_volume=%d", minVolume));
			}
		}

		static void appendFavoritesOnly(StringBuilder urlBuilder, boolean favoritesOnly)
		{
			if (favoritesOnly)
			{
				urlBuilder.append("&favorites_only=true");
			}
		}

		/**
		 * Append the player's real inventory coins for the web "Capital Active" card.
		 * Unlike the filter params above, zero is sent rather than omitted: a player with
		 * everything deployed into offers genuinely holds none, and dropping that would
		 * leave the stored figure overstated indefinitely. Null alone means "unknown".
		 * Kept off {@code appendSharedQueryParams} because /flip-finder has no use for it.
		 */
		static void appendInventoryGp(StringBuilder urlBuilder, Long inventoryGp)
		{
			if (inventoryGp != null)
			{
				urlBuilder.append(String.format("&inventory_gp=%d", inventoryGp));
			}
		}

		/**
		 * Fetch the bundled 2-minute poll ({@code GET /plugin/sync}) in one round-trip:
		 * recommendations, active flips, completed flips, statistics and entitlements.
		 * Query parameters mirror {@link #getFlipRecommendationsAsync} so the same
		 * panel inputs drive both.
		 */
		public CompletableFuture<PluginSyncResponse> getPluginSyncAsync(
			Long cashStack, Long inventoryGp, String flipStyle, int limit, Integer randomSeed, String timeframe,
			String rsn, Integer filledSlots, boolean isMembersWorld, int minProfit, int minVolume, boolean favoritesOnly)
		{
			StringBuilder urlBuilder = new StringBuilder(128);
			urlBuilder.append(String.format("/plugin/sync?limit=%d&flip_style=%s", limit, flipStyle));
			appendSharedQueryParams(urlBuilder, cashStack, randomSeed, timeframe, rsn, filledSlots, isMembersWorld);
			appendFilterParams(urlBuilder, minProfit, minVolume);
			appendInventoryGp(urlBuilder, inventoryGp);
			appendFavoritesOnly(urlBuilder, favoritesOnly);

			return fetch(request(urlBuilder.toString()), PluginSyncResponse.class);
		}

		/**
		 * Flush the last-known inventory coins as the player logs out, so the web
		 * "Capital Active" card does not sit on a reading up to a poll-interval old
		 * for the whole time they are offline. Recurring reporting rides
		 * {@link #getPluginSyncAsync} instead, so this fires once per session.
		 * Best-effort: failures are swallowed rather than delaying logout.
		 */
		public CompletableFuture<Boolean> pushRsnCapitalAsync(String rsn, Long inventoryGp)
		{
			JsonObject body = new JsonObject();
			body.addProperty(JSON_KEY_RSN, rsn);
			body.addProperty("inventory_gp", inventoryGp);

			return confirm(post("/rsn/capital", body), "push capital");
		}

		/**
		 * Get a flip adjustment recommendation from the backend.
		 * Checks whether a stale offer should be adjusted based on volume, timeframe, and market conditions.
		 */
		public CompletableFuture<FlipAdjustmentResponse> getFlipAdjustmentAsync(FlipAdjustmentRequest req)
		{
			return fetch(post("/flips/adjustment", gson.toJsonTree(req)), FlipAdjustmentResponse.class);
		}

		/**
		 * Clear the analysis cache
		 */
		public void clearCache()
		{
			analysisCache.clear();
			inFlightAnalysis.clear();
		}

		/**
		 * Remove a specific item from the cache
		 */
		public void invalidateCache(int itemId)
		{
			analysisCache.remove(itemId);
		}

		/**
		 * Inner class to store cached analysis with timestamp
		 */
		private static class CachedAnalysis
		{
			private final FlipAnalysis analysis;
			private final long timestamp;

			CachedAnalysis(FlipAnalysis analysis, long now)
			{
				this.analysis = analysis;
				this.timestamp = now;
			}

			boolean isExpired(long now)
			{
				return now - timestamp > CACHE_DURATION_MS;
			}
		}
	}

	/**
	 * Market-data endpoints: wiki real-time prices and per-item daily volume.
	 * Owns the wiki-price and daily-volume caches plus their in-flight dedup.
	 */
	public static class MarketDataEndpoints extends EndpointGroup
	{
		// In-memory cache of per-item 24h daily volume — short TTL so price-volume swings
		// are picked up the next time the user opens a buy window, but long enough to
		// avoid hitting the API on every offer-screen rebuild as the player adjusts qty.
		private static final long DAILY_VOLUME_CACHE_TTL_MS = 300_000;  // 5 minutes
		// Shorter TTL applied when a fetch fails (404/5xx/connection error). The GE
		// offer description is rebuilt every render frame, so without a negative
		// cache a persistent error (e.g. the endpoint missing on a stale API build)
		// fires one request per frame. We back off for a minute, then retry.
		private static final long DAILY_VOLUME_ERROR_CACHE_TTL_MS = 60_000;  // 1 minute

		// Cache for wiki prices: itemId -> WikiPrice
		private final Map<Integer, WikiPrice> wikiPriceCache = new ConcurrentHashMap<>();
		private final AtomicLong lastWikiPriceFetch = new AtomicLong(0);
		private final AtomicBoolean wikiPriceFetchInProgress = new AtomicBoolean(false);
		// Bumped by clearCache so a fetch still in flight from the previous economy is discarded.
		private final AtomicLong wikiPriceEpoch = new AtomicLong();

		private final Map<Integer, CachedDailyVolume> dailyVolumeCache = new ConcurrentHashMap<>();
		// In-flight fetches keyed by item id. onBeforeRender rebuilds the GE offer
		// description every render frame, so without deduping a cold cache opens one
		// connection per frame for the same item until the first response lands.
		private final Map<Integer, CompletableFuture<Integer>> inFlightDailyVolume = new ConcurrentHashMap<>();

		public MarketDataEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		public void clearCache()
		{
			wikiPriceEpoch.incrementAndGet();
			wikiPriceCache.clear();
			lastWikiPriceFetch.set(0);
			wikiPriceFetchInProgress.set(false);
			dailyVolumeCache.clear();
			inFlightDailyVolume.clear();
		}

		/**
		 * Get cached wiki price for an item. Returns null if not cached or expired.
		 * Call fetchWikiPrices() to populate the cache.
		 */
		public WikiPrice getWikiPrice(int itemId)
		{
			WikiPrice price = wikiPriceCache.get(itemId);
			if (price != null && !price.isExpired())
			{
				return price;
			}
			return null;
		}

		/**
		 * Last known price for this item even if it has aged out, or null if we have
		 * never held one. Callers that must compare a buy against insta-sell and a sell
		 * against insta-buy want this: a minute-old pair still answers that question,
		 * whereas a single blended price cannot answer it at all.
		 */
		public WikiPrice getLastKnownWikiPrice(int itemId)
		{
			return wikiPriceCache.get(itemId);
		}

		/**
		 * Fetch all wiki prices from the API and update the cache.
		 * This is rate-limited to once per minute.
		 */
		public void fetchWikiPrices()
		{
			long now = System.currentTimeMillis();
			if (now - lastWikiPriceFetch.get() < WikiPrice.WIKI_PRICE_REFRESH_INTERVAL_MS)
			{
				return;
			}

			if (!wikiPriceFetchInProgress.compareAndSet(false, true))
			{
				return;
			}

			lastWikiPriceFetch.set(now);
			long epoch = wikiPriceEpoch.get();

			Request.Builder requestBuilder = request("/plugin/prices").get();

			CompletableFuture<Void> future = transport.executeAuthenticatedAsync(requestBuilder, jsonData ->
			{
				if (epoch == wikiPriceEpoch.get())
				{
					parseWikiPriceResponse(jsonData);
				}
				return null;
			}, error -> log.warn("Failed to fetch wiki prices: {}", error));

			future.whenComplete((result, ex) ->
			{
				if (epoch == wikiPriceEpoch.get())
				{
					wikiPriceFetchInProgress.set(false);
				}
			});
		}

		/**
		 * Parse wiki price API response and update cache
		 */
		void parseWikiPriceResponse(String json)
		{
			JsonObject root = gson.fromJson(json, JsonObject.class);
			if (root == null)
			{
				return;
			}
			JsonObject data = root.getAsJsonObject("data");

			if (data == null)
			{
				return;
			}

			// Clear expired entries before adding new ones to prevent unbounded growth
			wikiPriceCache.values().removeIf(WikiPrice::isExpired);

			for (String key : data.keySet())
			{
				parseAndCacheItemPrice(key, data.getAsJsonObject(key));
			}
			log.debug("Updated wiki price cache with {} items", wikiPriceCache.size());
		}

		/**
		 * Parse and cache a single item's price data
		 */
		private void parseAndCacheItemPrice(String itemKey, JsonObject priceData)
		{
			try
			{
				int itemId = Integer.parseInt(itemKey);
				long high = getJsonLongOrZero(priceData, "high");
				long low = getJsonLongOrZero(priceData, "low");

				if (high > 0 || low > 0)
				{
					wikiPriceCache.put(itemId, new WikiPrice(high, low));
				}
			}
			catch (NumberFormatException ignored)
			{
				// Skip non-numeric keys
			}
		}

		/**
		 * Safely get a long value from JSON, returning 0 if null or missing
		 */
		private long getJsonLongOrZero(JsonObject obj, String key)
		{
			if (obj.has(key) && !obj.get(key).isJsonNull())
			{
				return obj.get(key).getAsLong();
			}
			return 0;
		}

		/**
		 * Check if wiki prices need to be refreshed
		 */
		public boolean needsWikiPriceRefresh()
		{
			return System.currentTimeMillis() - lastWikiPriceFetch.get() > WikiPrice.WIKI_PRICE_REFRESH_INTERVAL_MS;
		}

		/**
		 * Fetch the 24h daily trading volume for a single item.
		 */
		public CompletableFuture<Integer> getDailyVolumeAsync(int itemId)
		{
			CompletableFuture<Integer> cached = peekCachedDailyVolume(itemId);
			if (cached != null)
			{
				return cached;
			}

			return FlipSmartApiClient.dedupeInFlight(inFlightDailyVolume, itemId, () -> fetchDailyVolume(itemId));
		}

		private CompletableFuture<Integer> fetchDailyVolume(int itemId)
		{
			long epoch = wikiPriceEpoch.get();
			Request.Builder requestBuilder =
				request(String.format("/items/%d/daily-volume", itemId)).get();

			CompletableFuture<Integer> future = transport.executeAuthenticatedAsync(requestBuilder, jsonData ->
			{
				JsonObject obj = gson.fromJson(jsonData, JsonObject.class);
				Integer volume = (obj != null && obj.has("daily_volume") && !obj.get("daily_volume").isJsonNull())
					? obj.get("daily_volume").getAsInt()
					: null;
				if (epoch == wikiPriceEpoch.get())
				{
					dailyVolumeCache.put(itemId, new CachedDailyVolume(volume, DAILY_VOLUME_CACHE_TTL_MS));
				}
				return volume;
			});

			// On any non-2xx response executeAsync completes the future with null
			// WITHOUT running the handler above, so nothing gets cached. Record a
			// short-lived negative entry in that case to throttle the render loop.
			future.whenComplete((volume, ex) ->
			{
				if (epoch == wikiPriceEpoch.get() && !dailyVolumeCache.containsKey(itemId))
				{
					dailyVolumeCache.put(itemId, new CachedDailyVolume(null, DAILY_VOLUME_ERROR_CACHE_TTL_MS));
				}
			});

			return future;
		}

		/**
		 * Non-blocking peek into the daily-volume cache. Returns a completed future
		 * with the cached value when fresh, or {@code null} when not cached / expired.
		 * Safe to call from the RuneLite client thread (no network I/O, no locks).
		 */
		private CompletableFuture<Integer> peekCachedDailyVolume(int itemId)
		{
			CachedDailyVolume cached = dailyVolumeCache.get(itemId);
			if (cached == null || cached.isExpired())
			{
				return null;
			}
			return CompletableFuture.completedFuture(cached.volume);
		}

		/**
		 * Synchronous, non-blocking read of the daily-volume cache. Returns the
		 * cached value when fresh, or {@code null} when not cached / expired —
		 * never triggers a network fetch. Mirrors {@link #getWikiPrice(int)} so
		 * timer threads can build snapshots without blocking on I/O.
		 */
		public Integer getCachedDailyVolume(int itemId)
		{
			CompletableFuture<Integer> cached = peekCachedDailyVolume(itemId);
			return cached == null ? null : cached.join();
		}

		private static class CachedDailyVolume
		{
			private final Integer volume;
			private final long fetchedAt;
			private final long ttlMs;

			CachedDailyVolume(Integer volume, long ttlMs)
			{
				this.volume = volume;
				this.fetchedAt = System.currentTimeMillis();
				this.ttlMs = ttlMs;
			}

			boolean isExpired() { return System.currentTimeMillis() - fetchedAt > ttlMs; }
		}
	}

	/**
	 * Batch offer-action and sell-price-check advice endpoints.
	 */
	public static class OfferActionEndpoints extends EndpointGroup
	{
		public OfferActionEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		public CompletableFuture<OfferAdviceBatchResponse> postOfferActionsBatchAsync(List<OfferAdviceRequest> reqs)
		{
			JsonObject body = new JsonObject();
			body.add("offers", gson.toJsonTree(reqs));
			return fetch(post("/flip-finder/active/offer-actions", body), OfferAdviceBatchResponse.class);
		}

		public CompletableFuture<SellPriceCheckResponse> postSellPriceCheckAsync(SellPriceCheckRequest req)
		{
			return fetch(post("/flip-finder/active/sell-price-check", gson.toJsonTree(req)), SellPriceCheckResponse.class);
		}
	}

	/**
	 * V9 short-timeframe price-target endpoints: first-listing sell suggestion and the
	 * stateless re-adjustment ladder calc. Pricing/scenario math stays server-side.
	 */
	public static class PriceTargetEndpoints extends EndpointGroup
	{
		public PriceTargetEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		public CompletableFuture<PriceTargetResponse> getFirstListingAsync(int itemId, long buyPrice, long originalSellPrice, String rsn)
		{
			return fetch(request("/price-targets/" + itemId + "?buy_price=" + buyPrice
				+ "&original_sell_price=" + originalSellPrice + rsnParam("&", rsn)), PriceTargetResponse.class);
		}

		public CompletableFuture<ReadjustmentResponse> postReadjustmentAsync(int itemId, ReadjustmentRequest body)
		{
			return fetch(post(String.format("/price-targets/%d/readjustment", itemId), gson.toJsonTree(body)), ReadjustmentResponse.class);
		}
	}

	/**
	 * Trade Station slot-push endpoint (warms the web "Import from RuneLite" cache).
	 */
	public static class TradeStationEndpoints extends EndpointGroup
	{
		public TradeStationEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		/**
		 * Push the current open GE slot item IDs to the backend cache so the web
		 * Trade Station's "Import from RuneLite" button can read them. Best-effort —
		 * failures are swallowed by the caller because cache warmth is not critical
		 * to plugin operation.
		 */
		public CompletableFuture<Boolean> pushTradeStationSlotsAsync(String rsn, List<Integer> itemIds)
		{
			JsonObject body = new JsonObject();
			body.addProperty(JSON_KEY_RSN, rsn);
			body.add("item_ids", gson.toJsonTree(itemIds));

			return confirm(post("/trade-station/runelite-slots", body), "push Trade Station slots");
		}
	}

	/**
	 * Transaction recording and history backfill endpoints.
	 */
	public static class TransactionEndpoints extends EndpointGroup
	{
		public TransactionEndpoints(ApiHttpTransport transport)
		{
			super(transport);
		}

		/**
		 * Record a Grand Exchange transaction asynchronously
		 */
		public CompletableFuture<Void> recordTransactionAsync(TransactionRequest request)
		{
			JsonObject jsonBody = gson.toJsonTree(request).getAsJsonObject();
			// Gson drops nulls, but the name goes on the wire even when it is unknown.
			jsonBody.addProperty("item_name", request.itemName);
			if ("".equals(request.rsn))
			{
				jsonBody.remove(JSON_KEY_RSN);
			}
			if (request.totalQuantity != null && request.totalQuantity <= 0)
			{
				jsonBody.remove("total_quantity");
			}

			Request.Builder requestBuilder = post("/transactions", jsonBody);

			return transport.executeAuthenticatedAsync(requestBuilder, jsonData -> null);
		}

		/**
		 * Post every visible GE History row in a single batch. The server reconciles
		 * each row against the player's recent transactions via sum-and-delta dedup,
		 * inserting only the missing quantity per row (or skipping if real-time
		 * already captured the trade).
		 */
		public CompletableFuture<Void> recordHistoryBackfillBatchAsync(String rsn, List<HistoryBackfillEntry> entries)
		{
			JsonObject body = new JsonObject();
			body.addProperty(JSON_KEY_RSN, rsn);
			body.add("entries", gson.toJsonTree(entries));

			Request.Builder requestBuilder = post("/transactions/history-backfill-batch", body);

			return transport.executeAuthenticatedAsync(requestBuilder, jsonData ->
			{
				JsonObject resp = gson.fromJson(jsonData, JsonObject.class);
				log.info("History backfill batch: inserted={} deduped={}",
					resp.has("inserted") ? resp.get("inserted").getAsInt() : 0,
					resp.has("deduped") ? resp.get("deduped").getAsInt() : 0);
				return null;
			}).thenApply(v -> null);
		}
	}
}
