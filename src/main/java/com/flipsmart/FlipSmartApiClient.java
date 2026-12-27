package com.flipsmart;

import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.dto.Dtos.FlipFinderResponse;
import com.flipsmart.api.dto.Dtos.PluginSyncResponse;
import com.flipsmart.api.endpoints.Endpoints.ActiveFlipEndpoints;
import com.flipsmart.api.endpoints.Endpoints.ActiveFlipsSnapshotEndpoints;
import com.flipsmart.api.endpoints.Endpoints.BankSnapshotEndpoints;
import com.flipsmart.api.endpoints.Endpoints.BlocklistEndpoints;
import com.flipsmart.api.endpoints.Endpoints.FavoritesEndpoints;
import com.flipsmart.api.endpoints.Endpoints.FlipsEndpoints;
import com.flipsmart.api.endpoints.Endpoints.MarketDataEndpoints;
import com.flipsmart.api.endpoints.Endpoints.OfferActionEndpoints;
import com.flipsmart.api.endpoints.Endpoints.PriceTargetEndpoints;
import com.flipsmart.api.endpoints.Endpoints.TradeStationEndpoints;
import com.flipsmart.api.endpoints.Endpoints.TransactionEndpoints;
import com.google.gson.Gson;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;

/**
 * Facade over the FlipSmart API. Delegates transport + auth/session to
 * {@link ApiHttpTransport} and each endpoint family to a cohesive group in
 * {@code com.flipsmart.api.endpoints}. Every public method here is a thin
 * delegation; consumers and tests see an unchanged surface.
 */
@Slf4j
@Singleton
public class FlipSmartApiClient
{
	private final FlipSmartConfig config;
	@Delegate
	private final ApiHttpTransport transport;
	@Delegate(excludes = CacheOwner.class)
	private final FlipsEndpoints flips;
	@Delegate
	private final TransactionEndpoints transactions;
	@Delegate
	private final ActiveFlipEndpoints activeFlips;
	@Delegate
	private final OfferActionEndpoints offerActions;
	@Delegate
	private final PriceTargetEndpoints priceTargets;
	@Delegate(excludes = CacheOwner.class)
	private final MarketDataEndpoints marketData;
	@Delegate
	private final BankSnapshotEndpoints bankSnapshots;
	@Delegate
	private final BlocklistEndpoints blocklists;
	@Delegate
	private final TradeStationEndpoints tradeStation;
	@Delegate
	private final FavoritesEndpoints favorites;
	@Delegate
	private final ActiveFlipsSnapshotEndpoints activeFlipsSnapshot;

	/** Both caching groups have a clearCache(), so the combined one below is written out. */
	private interface CacheOwner
	{
		void clearCache();
	}

	@Inject
	public FlipSmartApiClient(FlipSmartConfig config, Gson gson, OkHttpClient okHttpClient)
	{
		// Use the injected Gson's builder to create a customized instance
		this.config = config;
		// Derive from the injected OkHttpClient as required by RuneLite — newBuilder()
		// shares its connection pool and dispatcher — adding a hard per-call timeout
		OkHttpClient timeoutClient = okHttpClient.newBuilder()
			.callTimeout(15, TimeUnit.SECONDS)
			.build();
		this.transport = new ApiHttpTransport(timeoutClient, ApiHttpTransport.snakeCase(gson), config);

		this.flips = new FlipsEndpoints(transport);
		this.transactions = new TransactionEndpoints(transport);
		this.activeFlips = new ActiveFlipEndpoints(transport);
		this.offerActions = new OfferActionEndpoints(transport);
		this.priceTargets = new PriceTargetEndpoints(transport);
		this.marketData = new MarketDataEndpoints(transport);
		this.bankSnapshots = new BankSnapshotEndpoints(transport);
		this.blocklists = new BlocklistEndpoints(transport);
		this.tradeStation = new TradeStationEndpoints(transport);
		this.favorites = new FavoritesEndpoints(transport);
		this.activeFlipsSnapshot = new ActiveFlipsSnapshotEndpoints(transport);
	}

	public CompletableFuture<FlipFinderResponse> getFlipRecommendationsAsync(
		Long cashStack, String flipStyle, int limit, Integer randomSeed, String timeframe, String rsn,
		Integer filledSlots, boolean isMembersWorld, boolean favoritesOnly)
	{
		return flips.getFlipRecommendationsAsync(cashStack, flipStyle, limit, randomSeed, timeframe, rsn,
			filledSlots, isMembersWorld, config.minimumProfit(), config.minimumVolume(), favoritesOnly);
	}

	public CompletableFuture<PluginSyncResponse> getPluginSyncAsync(
		Long cashStack, Long inventoryGp, String flipStyle, int limit, Integer randomSeed, String timeframe,
		String rsn, Integer filledSlots, boolean isMembersWorld, boolean favoritesOnly)
	{
		return flips.getPluginSyncAsync(cashStack, inventoryGp, flipStyle, limit, randomSeed, timeframe, rsn,
			filledSlots, isMembersWorld, config.minimumProfit(), config.minimumVolume(), favoritesOnly);
	}

	public void clearCache()
	{
		flips.clearCache();
		marketData.clearCache();
	}

	/**
	 * Share a single in-flight fetch per key. Callers arriving while a fetch is
	 * running get the same future instead of starting their own; the entry is
	 * cleared on completion so a later (post-TTL) call can fetch again. Callers
	 * are serialized on the client thread, so a plain get-then-put is safe here.
	 */
	public static CompletableFuture<Integer> dedupeInFlight(
		Map<Integer, CompletableFuture<Integer>> inFlight,
		int itemId,
		Supplier<CompletableFuture<Integer>> fetcher)
	{
		CompletableFuture<Integer> existing = inFlight.get(itemId);
		if (existing != null)
		{
			return existing;
		}
		CompletableFuture<Integer> future = fetcher.get();
		inFlight.put(itemId, future);
		future.whenComplete((v, ex) -> inFlight.remove(itemId, future));
		return future;
	}
}
