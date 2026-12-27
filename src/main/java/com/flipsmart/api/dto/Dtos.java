package com.flipsmart.api.dto;

import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.domain.flip.CompletedFlip;
import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.domain.offer.OfferAction;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.annotations.SerializedName;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

/**
 * Wire types for the FlipSmart API, grouped into one container.
 *
 * <p>These are small data holders that each cost a package declaration and an import
 * block of their own as separate files. Nesting them here removes that per-file
 * overhead, which the plugin-hub token budget counts. Every nested type stays
 * {@code public static} so Gson can instantiate it and call sites can import it
 * directly as {@code com.flipsmart.api.dto.Dtos.TypeName}.
 */
public final class Dtos
{
	private Dtos()
	{
	}

	/**
	 * Response from the active flips API endpoint
	 */
	@Data
	public static class ActiveFlipsResponse
	{
		private List<ActiveFlip> activeFlips;

		private long totalInvested;
	}

	/**
	 * Authentication result with status and message
	 */
	@RequiredArgsConstructor
	public static class AuthResult
	{
		public final boolean success;
		public final String message;
	}

	/**
	 * Data class for bank snapshot item
	 */
	@RequiredArgsConstructor
	public static class BankItem
	{
		public final int itemId;
		public final int quantity;
		public final long valuePerItem;
	}

	/**
	 * Data class for an inventory or gear item.
	 * Backend prices these server-side, so no value_per_item is sent.
	 */
	@RequiredArgsConstructor
	public static class BankItemId
	{
		public final int itemId;
		public final int quantity;
	}

	/**
	 * Response from creating a bank snapshot
	 */
	@Data
	public static class BankSnapshotResponse
	{
		private int id;

		private String rsn;

		private long totalValue;

		private long inventoryValue;

		private long geOffersValue;

		private long totalWealth;

		private int itemCount;

		private String snapshotTime;

		private String message;
	}

	/**
	 * Outcome of a bank snapshot upload. The server answers HTTP 429 when a
	 * snapshot was already taken inside its 24h window; that is an expected
	 * outcome rather than a failure, so callers can back off without surfacing
	 * an error to the player.
	 */
	@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
	public static final class BankSnapshotResult
	{
		@Getter
		private final BankSnapshotResponse response;
		@Getter
		private final boolean rateLimited;

		public static BankSnapshotResult success(BankSnapshotResponse response)
		{
			return new BankSnapshotResult(response, false);
		}

		public static BankSnapshotResult rateLimitedResult()
		{
			return new BankSnapshotResult(null, true);
		}

		public static BankSnapshotResult failure()
		{
			return new BankSnapshotResult(null, false);
		}

		public boolean isSuccess()
		{
			return response != null;
		}

	}

	/**
	 * Summary of a blocklist for display in the plugin dropdown.
	 */
	@Data
	public static class BlocklistSummary
	{
		private int id;
		private String name;
		private String description;
		private int itemCount;
		private String shareId;
		private boolean isPublic;
		private boolean isActive;
		private String createdAt;
	}

	/**
	 * Response from the /blocklists endpoint containing user's blocklists.
	 */
	@Data
	public static class BlocklistsResponse
	{
		private List<BlocklistSummary> blocklists;
		private int count;
	}

	/**
	 * Response from the completed flips API endpoint
	 */
	@Data
	public static class CompletedFlipsResponse
	{
		private List<CompletedFlip> flips;

		private int count;
	}

	/**
	 * Response from starting device authorization
	 */
	@Getter
	@Setter
	public static class DeviceAuthResponse
	{
		private String deviceCode;
		private String verificationUrl;
		private int expiresIn;
		private int pollInterval;
	}

	/**
	 * Response from polling device authorization status
	 */
	@Getter
	@Setter
	public static class DeviceStatusResponse
	{
		private String status;  // pending, authorized, expired
		private String accessToken;
		private String refreshToken;  // For session persistence across client restarts
	}

	/**
	 * Parsed {@code GET /auth/entitlements} response. Replaces the hand-rolled
	 * {@code JsonObject} walk that previously lived in the transport.
	 *
	 * <p>Premium is held as a raw {@link JsonElement} rather than a {@code Boolean}
	 * so a non-primitive {@code is_premium} (object/array) defaults to false instead
	 * of throwing during deserialization, preserving the original defensive parse.
	 */
	public static class EntitlementsResponse
	{
		private static final String STATUS_BLOCKED = "blocked";

		@SerializedName("is_premium")
		private JsonElement premiumElement;

		private RsnEntitlement rsnEntitlement;

		public static EntitlementsResponse fromJson(Gson gson, String body)
		{
			EntitlementsResponse parsed = gson.fromJson(body, EntitlementsResponse.class);
			return parsed != null ? parsed : new EntitlementsResponse();
		}

		public boolean isPremium()
		{
			return premiumElement != null && premiumElement.isJsonPrimitive() && premiumElement.getAsBoolean();
		}

		public boolean isRsnBlocked()
		{
			return rsnEntitlement != null && STATUS_BLOCKED.equals(rsnEntitlement.status);
		}

		private static class RsnEntitlement
		{
			private String status;
		}
	}

	@Data
	public static class FavoriteItem
	{
		private int itemId;

		private String itemName;

		private Long buyPrice;

		private Long sellPrice;

		private Integer buyLimit;

		private Boolean hasBuyLimit;

		private long margin;

		private long profit;

		private int volume;

		private int riskScore;

		private String riskRating;
	}

	@Data
	public static class FavoritesResponse
	{
		private List<FavoriteItem> items;

		private int count;
	}

	/**
	 * Request parameters for the flip adjustment API.
	 */
	@Builder
	public static class FlipAdjustmentRequest
	{
		public final int itemId;
		public final boolean isBuyOffer;
		public final long offerPrice;
		public final long averageBuyPrice;
		public final int minutesSinceOffer;
		public final int adjustmentCount;
		public final int quantityFilled;
		public final int totalQuantity;
		public final String timeframe;
		public final String rsn;
		public final String style;
	}

	/**
	 * Response from the /flips/adjustment API endpoint.
	 * Contains a recommendation for adjusting a stale flip offer.
	 */
	@Data
	public static class FlipAdjustmentResponse
	{
		private String action;

		private Long recommendedPrice;

		private Long currentMargin;

		private long breakevenPrice;

		private int adjustmentCount;

		private String message;

		private Integer dailyVolume;

		private Integer nextCheckMinutes;

		/**
		 * Whether this response recommends taking an action (not hold).
		 */
		public boolean isActionRequired()
		{
			return !"hold".equals(action);
		}

		/**
		 * Whether this asks the player to act on an offer at {@code offerPrice}; a re-price to that same price does not.
		 */
		public boolean needsActionOn(long offerPrice)
		{
			if (isReadjustBuy() || isReadjustSell())
			{
				return recommendedPrice != null && recommendedPrice != offerPrice;
			}
			return isActionRequired();
		}

		/**
		 * Whether this response recommends adjusting a buy price.
		 */
		public boolean isReadjustBuy()
		{
			return "readjust_buy".equals(action);
		}

		/**
		 * Whether this response recommends adjusting a sell price.
		 */
		public boolean isReadjustSell()
		{
			return "readjust_sell".equals(action);
		}

		/**
		 * Whether this response recommends cancelling and selling.
		 */
		public boolean isCancelAndSell()
		{
			return "cancel_and_sell".equals(action);
		}
	}

	@Data
	public static class FlipFinderResponse
	{
		private String flipStyle;

		private Long cashStack;

		private Double perSlotBudget;

		private int totalItemsAnalyzed;

		private int itemsMatchingCriteria;

		private List<FlipRecommendation> recommendations;

		private Subscription subscription;

		/** Server-supplied message shown in place of an empty recommendation list. */
		private String notice;

		/**
		 * Check if the user has premium subscription
		 */
		public boolean isPremium()
		{
			return subscription != null && "premium".equals(subscription.getTier());
		}

		@Getter
	@Setter
		public static class Subscription
		{
			private String tier;

			private Integer recommendationLimit;
		}
	}

	/**
	 * Response from the /flips/statistics API endpoint.
	 * Provides aggregate flip performance stats over a time period.
	 */
	@Data
	public static class FlipStatisticsResponse
	{
		private int totalFlips;

		private int successfulFlips;

		private long totalProfit;

		private double successRate;

		private double averageRoi;
	}

	/**
	 * Single GE History row, used by recordHistoryBackfillBatchAsync.
	 */
	@RequiredArgsConstructor
	public static class HistoryBackfillEntry
	{
		public final int itemId;
		public final String itemName;
		public final boolean isBuy;
		public final int quantity;
		public final long pricePerItem;
		public final Long offerId;
	}

	@Data
	public static class OfferAdviceBatchResponse
	{
		private List<OfferAdviceResult> results;
	}

	@Getter
	@Builder
	public static class OfferAdviceRequest
	{
		private final int itemId;
		private final String pool;
		private final String side;
		private final String stage;
		private final Long listedAtMillis;
		private final long listedPrice;
		private final int listedQuantity;
		private final int filledQuantity;
		private final Long lastFillAtMillis;
		private final Long currentMarketHigh;
		private final Long currentMarketLow;
		private final Long userAvgBuyPrice;

		// Courier state (#918): the backend advisor is stateless, so cross-poll
		// state travels on the request and is echoed back from the previous response.
		private final Long originalMargin;
		private final Long previousPositionMargin;
		private final int consecutiveMarginDecreases;
		private final double cumulativeMarginReductionPct;

		public static String toIsoUtc(long epochMillis)
		{
			if (epochMillis <= 0)
			{
				return null;
			}
			return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis));
		}
	}

	@Data
	public static class OfferAdviceResponse
	{
		private String action;
		private String reason;

		private Long newPrice;

		private Long netProfitEstimate;

		// Courier state (#918) echoed back to the plugin for the next poll.
		private Long positionMargin;

		private int consecutiveMarginDecreases;

		private double cumulativeMarginReductionPct;

		@Getter @Setter
		private transient Integer itemIdHint;

		public OfferAction getActionEnum()
		{
			return OfferAction.fromWire(action);
		}
	}

	@Data
	@EqualsAndHashCode(callSuper = true)
	public static class OfferAdviceResult extends OfferAdviceResponse
	{
		private int itemId;
	}

	/**
	 * Parsed {@code GET /plugin/sync} response — the bundled 2-minute poll.
	 *
	 * Each sub-payload is byte-equal to its standalone endpoint's response, so the
	 * existing per-endpoint DTOs deserialize the bundle directly. Any field may be
	 * null when that sub-fetch failed server-side; callers skip a null payload and
	 * leave the corresponding UI section unchanged. The webhook and _meta fields
	 * from the endpoint are intentionally omitted — the poll does not consume them.
	 */
	@Data
	public static class PluginSyncResponse
	{
		private int version;

		private FlipFinderResponse flipFinder;

		private ActiveFlipsResponse activeFlips;

		private CompletedFlipsResponse completedFlips;

		private FlipStatisticsResponse statistics;

		private List<Integer> favoriteItemIds;

		// The endpoint also returns `entitlements`, but the poll does not consume it:
		// premium is sourced from the flip_finder payload (see FlipFinderPanel), and the
		// EntitlementSnapshot shape has no top-level is_premium for this DTO to read.
	}

	@Getter
	@Builder
	public static class SellPriceCheckRequest
	{
		private final int itemId;
		private final long originalSellPrice;
		private final long currentMarketHigh;
		private final int dailyVolume;
		private final String timeframe;
		private final String style;
		private final String rsn;
	}

	@Data
	public static class SellPriceCheckResponse
	{
		private long recommendedSellPrice;

		private String reason;
	}

	/**
	 * Response from GET /price-targets/{id}. When the first-listing params (buy_price +
	 * original_sell_price) are supplied, the listing_* / scenario fields are populated;
	 * otherwise they are null. scenario is "A" | "B" | "C" and drives the re-adjustment
	 * ladder; scenario_b_mid is only set for scenario B.
	 */
	@Data
	public static class PriceTargetResponse
	{
		private long recommendedBuyPrice;

		private long recommendedSellPrice;

		private Long listingSellPrice;

		private String listingStrategy;

		private String scenario;

		private Long scenarioBMid;
	}

	/**
	 * Response from POST /price-targets/{id}/readjustment. action is
	 * "relist" | "prompt_sell" | "bypass_to_ladder2"; listing_price is null only for a bypass.
	 */
	@Data
	public static class ReadjustmentResponse
	{
		private String action;

		private Long listingPrice;

		private String disposition;
	}

	/**
	 * Data class for transaction request parameters (use Builder to construct)
	 */
	@Builder(builderClassName = "Builder", builderMethodName = "blankBuilder")
	public static class TransactionRequest
	{
		public final int itemId;
		public final String itemName;
		public final boolean isBuy;
		public final int quantity;
		public final long pricePerItem;
		public final Integer geSlot;
		public final Long recommendedSellPrice;
		public final String rsn;
		public final Integer totalQuantity;
		public final String idempotencyKey;
		public final Long offerId;
		public final Integer roundTripId;
		public final Integer slotGeneration;
		public final String timeframe;

		public static Builder builder(int itemId, String itemName, boolean isBuy, int quantity, long pricePerItem)
		{
			return blankBuilder().itemId(itemId).itemName(itemName).isBuy(isBuy).quantity(quantity).pricePerItem(pricePerItem);
		}
	}

	/**
	 * Real-time price data from the wiki API
	 */
	public static class WikiPrice
	{
		// Public so MarketDataEndpoints can share this instead of keeping its own
		// copy in sync by hand.
		public static final long WIKI_PRICE_CACHE_DURATION_MS = 60_000; // 1 minute cache

		// Refresh ahead of expiry. When the two were equal a refetch could only begin
		// once entries had already gone stale, so every minute there was a window where
		// competitiveness was decided on a different basis and slot borders flipped.
		public static final long WIKI_PRICE_REFRESH_INTERVAL_MS = 45_000;

		public final long instaBuy;   // High price - what buyers pay to instant-buy
		public final long instaSell;  // Low price - what sellers receive when instant-selling
		public final long fetchedAt;

		public WikiPrice(long instaBuy, long instaSell)
		{
			this.instaBuy = instaBuy;
			this.instaSell = instaSell;
			this.fetchedAt = System.currentTimeMillis();
		}

		public boolean isExpired()
		{
			return System.currentTimeMillis() - fetchedAt > WIKI_PRICE_CACHE_DURATION_MS;
		}

		/**
		 * Midpoint of instant-buy and instant-sell, used as a safe exit fallback when
		 * a mode's target price is unavailable. Degrades to whichever side is present.
		 */
		public long midPrice()
		{
			if (instaBuy <= 0)
			{
				return Math.max(instaSell, 0);
			}
			if (instaSell <= 0)
			{
				return instaBuy;
			}
			return (instaBuy + instaSell) / 2;
		}
	}

}
