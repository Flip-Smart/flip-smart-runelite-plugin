package com.flipsmart;

import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.dto.Dtos.FlipFinderResponse;
import com.flipsmart.api.dto.Dtos.OfferAdviceRequest;
import com.flipsmart.api.dto.Dtos.PluginSyncResponse;
import com.flipsmart.api.dto.Dtos.SellPriceCheckRequest;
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
import com.google.gson.JsonObject;
import java.util.List;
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
	private static final String JSON_KEY_ITEM_ID = "item_id";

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

	public static JsonObject buildReadjustmentBody(String scenario, int ladder, long buyPrice, int totalQty,
		int remainingQty, long realizedProfit, long originalTarget, Long currentInstantSell,
		Long scenarioBMid, Long seed)
	{
		JsonObject body = new JsonObject();
		body.addProperty("scenario", scenario);
		body.addProperty("ladder", ladder);
		body.addProperty("buy_price", buyPrice);
		body.addProperty("total_qty", totalQty);
		body.addProperty("remaining_qty", remainingQty);
		body.addProperty("realized_profit", realizedProfit);
		body.addProperty("original_target", originalTarget);
		if (currentInstantSell != null)
		{
			body.addProperty("current_instant_sell", currentInstantSell);
		}
		if (scenarioBMid != null)
		{
			body.addProperty("scenario_b_mid", scenarioBMid);
		}
		if (seed != null)
		{
			body.addProperty("seed", seed);
		}
		return body;
	}

	public static JsonObject buildOfferActionBody(OfferAdviceRequest req)
	{
		JsonObject body = new JsonObject();
		body.addProperty(JSON_KEY_ITEM_ID, req.getItemId());
		body.addProperty("pool", req.getPool());
		body.addProperty("side", req.getSide());
		body.addProperty("stage", req.getStage());
		String listedAt = req.getListedAtMillis() == null ? null : OfferAdviceRequest.toIsoUtc(req.getListedAtMillis());
		if (listedAt != null)
		{
			body.addProperty("listed_at", listedAt);
		}
		body.addProperty("listed_price", req.getListedPrice());
		body.addProperty("listed_quantity", req.getListedQuantity());
		body.addProperty("filled_quantity", req.getFilledQuantity());
		String lastFill = req.getLastFillAtMillis() == null ? null : OfferAdviceRequest.toIsoUtc(req.getLastFillAtMillis());
		if (lastFill != null)
		{
			body.addProperty("last_fill_at", lastFill);
		}
		if (req.getCurrentMarketHigh() != null)
		{
			body.addProperty("current_market_high", req.getCurrentMarketHigh());
		}
		if (req.getCurrentMarketLow() != null)
		{
			body.addProperty("current_market_low", req.getCurrentMarketLow());
		}
		if (req.getUserAvgBuyPrice() != null)
		{
			body.addProperty("user_avg_buy_price", req.getUserAvgBuyPrice());
		}
		if (req.getOriginalMargin() != null)
		{
			body.addProperty("original_margin", req.getOriginalMargin());
		}
		if (req.getPreviousPositionMargin() != null)
		{
			body.addProperty("previous_position_margin", req.getPreviousPositionMargin());
		}
		body.addProperty("consecutive_margin_decreases", req.getConsecutiveMarginDecreases());
		body.addProperty("cumulative_margin_reduction_pct", req.getCumulativeMarginReductionPct());
		return body;
	}

	public static JsonObject buildOfferActionsBody(List<OfferAdviceRequest> reqs)
	{
		JsonObject body = new JsonObject();
		com.google.gson.JsonArray offers = new com.google.gson.JsonArray();
		for (OfferAdviceRequest req : reqs)
		{
			offers.add(buildOfferActionBody(req));
		}
		body.add("offers", offers);
		return body;
	}

	public static JsonObject buildSellPriceCheckBody(SellPriceCheckRequest req)
	{
		JsonObject body = new JsonObject();
		body.addProperty(JSON_KEY_ITEM_ID, req.getItemId());
		body.addProperty("original_sell_price", req.getOriginalSellPrice());
		body.addProperty("current_market_high", req.getCurrentMarketHigh());
		body.addProperty("daily_volume", req.getDailyVolume());
		if (req.getTimeframe() != null)
		{
			body.addProperty("timeframe", req.getTimeframe());
		}
		if (req.getStyle() != null)
		{
			body.addProperty("style", req.getStyle());
		}
		if (req.getRsn() != null)
		{
			body.addProperty("rsn", req.getRsn());
		}
		return body;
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
