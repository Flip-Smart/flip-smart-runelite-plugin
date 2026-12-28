package com.flipsmart;

import com.flipsmart.api.dto.Dtos.FlipAdjustmentRequest;
import com.flipsmart.api.dto.Dtos.FlipAdjustmentResponse;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.util.GpUtils;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.ObjIntConsumer;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * Tracks adjustment timers for manual (non-auto-recommend) flip offers.
 * When a manual buy or sell offer becomes stale, calls the backend /flips/adjustment
 * endpoint and prompts the user with a recommended price change.
 *
 * <p>This complements AutoRecommendService's built-in adjustment timers by providing
 * the same staleness detection for manual flips. Unlike auto mode (which uses local
 * recommendation data), manual mode calls the backend API for adjustment recommendations.</p>
 */
@Slf4j
@RequiredArgsConstructor
public class ManualAdjustmentTracker
{
	/**
	 * Per-offer state for tracking adjustment timers and counts.
	 */
	private static class OfferAdjustmentState
	{
		final int itemId;
		final String itemName;
		final boolean isBuy;
		final int geSlot;
		long deadlineMs;
		int adjustmentCount;
		long averageBuyPrice;

		OfferAdjustmentState(int itemId, String itemName, boolean isBuy, int geSlot,
			long deadlineMs, long averageBuyPrice)
		{
			this.itemId = itemId;
			this.itemName = itemName;
			this.isBuy = isBuy;
			this.geSlot = geSlot;
			this.deadlineMs = deadlineMs;
			this.adjustmentCount = 0;
			this.averageBuyPrice = averageBuyPrice;
		}
	}

	private final FlipSmartApiClient apiClient;
	private final FlipSmartConfig config;
	private final OfferStore offerStore;

	private final Map<Integer, OfferAdjustmentState> trackedOffers = new ConcurrentHashMap<>();

	// Callback to show adjustment prompts in FlipAssistOverlay
	@Setter
	private volatile ObjIntConsumer<String> onAdjustmentPrompt = (msg, itemId) -> { };

	@Setter
	private volatile IntConsumer onPromptCleared = itemId -> { };

	private enum PromptKind { LIST, COLLECT }

	private final Map<Integer, PromptKind> shownPrompts = new ConcurrentHashMap<>();

	// Callback to set a FocusedFlip for buy adjustments
	@Setter
	private volatile BiConsumer<FocusedFlip, String> onFocusFlip = (focus, msg) -> { };

	// Callback to highlight a GE slot for adjustment
	@Setter
	private volatile BiConsumer<Integer, Long> onHighlightSlot = (slot, price) -> { };

	// Callback to clear a GE slot highlight
	@Setter
	private volatile IntConsumer onClearHighlight = slot -> { };

	// Callback to highlight an inventory item for sell adjustments
	@Setter
	private volatile IntConsumer onHighlightInventoryItem = itemId -> { };

	// Callback to clear an inventory item highlight
	@Setter
	private volatile IntConsumer onClearInventoryItem = itemId -> { };

	// Callback to persist adjusted sell price to session
	@Setter
	private volatile BiConsumer<Integer, Long> onSellPriceAdjusted = (itemId, price) -> { };

	@Setter
	private volatile Supplier<String> rsnSupplier = () -> null;
	@Setter
	private volatile IntPredicate v9OwnsSell = itemId -> false;

	/**
	 * Schedule an adjustment timer for a manual offer.
	 *
	 * @param averageBuyPrice cost basis; a buy's own offer price
	 */
	public void scheduleAdjustment(int itemId, String itemName, boolean isBuy, int geSlot, long averageBuyPrice)
	{
		trackedOffers.put(geSlot, new OfferAdjustmentState(itemId, itemName, isBuy, geSlot,
			System.currentTimeMillis() + AdjustmentTimerUtils.INITIAL_CHECK_DELAY_MS, averageBuyPrice));
		log.debug("Manual adjustment timer scheduled for {} (slot {}, buy={})", itemName, geSlot, isBuy);
	}

	/**
	 * Reset the adjustment timer for a GE slot (e.g., after a partial fill).
	 */
	public void resetTimer(int geSlot)
	{
		OfferAdjustmentState state = trackedOffers.get(geSlot);
		if (state == null)
		{
			return;
		}
		state.deadlineMs = System.currentTimeMillis() + AdjustmentTimerUtils.INITIAL_CHECK_DELAY_MS;
		clearHighlights(state);
		log.debug("Manual adjustment timer reset for slot {} ({}m)", geSlot,
			AdjustmentTimerUtils.INITIAL_CHECK_DELAY_MS / 60000);
	}

	/**
	 * Clear the adjustment timer for a GE slot (e.g., on completion or cancellation).
	 */
	public void clearTimer(int geSlot)
	{
		OfferAdjustmentState removed = trackedOffers.remove(geSlot);
		if (removed != null)
		{
			log.debug("Manual adjustment timer cleared for {} (slot {})", removed.itemName, geSlot);
			clearHighlights(removed);
		}
	}

	private void clearHighlights(OfferAdjustmentState state)
	{
		onClearHighlight.accept(state.geSlot);
		if (!state.isBuy)
		{
			onClearInventoryItem.accept(state.itemId);
		}
	}

	/**
	 * Clear all tracked timers (e.g., on logout).
	 */
	public void clearAll()
	{
		trackedOffers.values().forEach(this::clearHighlights);
		trackedOffers.clear();
	}

	/**
	 * Check all adjustment timers and fire API calls for expired ones.
	 * Called periodically from the plugin's refresh timer. Offer state is read
	 * from the authoritative {@link OfferStore} keyed by GE slot.
	 */
	public void checkTimers()
	{
		if (trackedOffers.isEmpty())
		{
			return;
		}

		long now = System.currentTimeMillis();
		Iterator<Map.Entry<Integer, OfferAdjustmentState>> iter = trackedOffers.entrySet().iterator();

		while (iter.hasNext())
		{
			Map.Entry<Integer, OfferAdjustmentState> entry = iter.next();
			OfferRecord offer = offerStore.bySlot(entry.getKey());
			OfferAdjustmentState state = entry.getValue();

			if (shouldRemoveTimer(offer))
			{
				iter.remove();
			}
			else if (now >= state.deadlineMs)
			{
				processExpiredTimer(state, offer);
			}
		}
	}

	private boolean shouldRemoveTimer(OfferRecord offer)
	{
		// Only remove if offer is gone (slot freed / collected) or fully filled.
		// Partial fills don't remove the timer — the API decides whether to hold or adjust.
		return offer == null || offer.getState() == OfferState.FILLED || offer.isDismissedSell();
	}

	private void processExpiredTimer(OfferAdjustmentState state, OfferRecord offer)
	{
		// V9 owns this item's sell once it is tracking the flip; keep the legacy path off it.
		if (!state.isBuy && v9OwnsSell.test(state.itemId))
		{
			return;
		}
		long minutesSinceOffer = (System.currentTimeMillis() - offer.getEffectiveLastActivityAtMillis()) / 60000;
		String timeframe = config.flipTimeframe().getApiValue();
		String style = config.flipStyle().getApiValue();
		String rsn = rsnSupplier.get();
		int filledAtRequest = offer.getFilledQuantity();

		apiClient.getFlipAdjustmentAsync(FlipAdjustmentRequest.builder()
			.itemId(state.itemId)
			.isBuyOffer(state.isBuy)
			.offerPrice(offer.getPrice())
			.averageBuyPrice(state.averageBuyPrice)
			.minutesSinceOffer((int) minutesSinceOffer)
			.adjustmentCount(state.adjustmentCount)
			.quantityFilled(offer.getFilledQuantity())
			.totalQuantity(offer.getTotalQuantity())
			.timeframe(timeframe)
			.rsn(rsn)
			.style(style)
			.build()
		).thenAccept(response ->
		{
			if (response == null)
			{
				return;
			}
			// Filled mid-request: this verdict is stale.
			OfferRecord current = offerStore.bySlot(state.geSlot);
			if (current == null || current.getFilledQuantity() != filledAtRequest || current.isDismissedSell())
			{
				return;
			}

			if (response.needsActionOn(offer.getPrice()))
			{
				handleAdjustmentRecommendation(state, offer, response);
				state.adjustmentCount++;
			}
			else
			{
				clearHighlights(state);
			}

			// Reschedule using API-provided next_check_minutes (source of truth)
			state.deadlineMs = System.currentTimeMillis()
				+ AdjustmentTimerUtils.nextCheckDelayMs(response.getNextCheckMinutes());

		}).exceptionally(e ->
		{
			log.debug("Failed to get adjustment recommendation for {}: {}",
				state.itemName, e.getMessage());
			// Reschedule with fallback delay on error
			state.deadlineMs = System.currentTimeMillis() + AdjustmentTimerUtils.FALLBACK_CHECK_DELAY_MS;
			return null;
		});

		// Don't remove from iterator — we reschedule in the callback
	}

	private void handleAdjustmentRecommendation(OfferAdjustmentState state,
		OfferRecord offer, FlipAdjustmentResponse response)
	{
		if (response.isReadjustBuy() && response.getRecommendedPrice() != null)
		{
			handleBuyAdjustment(state, offer, response);
		}
		else if (response.isReadjustSell() && response.getRecommendedPrice() != null)
		{
			handleSellAdjustment(state, offer, response);
		}
		else if (response.isCancelAndSell())
		{
			handleCancelAndSell(state, response);
		}
	}

	private void handleCancelAndSell(OfferAdjustmentState state, FlipAdjustmentResponse response)
	{
		if (response.getMessage() != null && !response.getMessage().isEmpty())
		{
			notifyPrompt(response.getMessage(), state.itemId);
		}
		OfferRecord buy = offerStore.bySlot(state.geSlot);
		if (response.getRecommendedPrice() != null && (buy == null || !buy.isDismissed()))
		{
			// Overnight exit that already bought items: surface the sell price to list at.
			onHighlightSlot.accept(state.geSlot, response.getRecommendedPrice());
			onHighlightInventoryItem.accept(state.itemId);
			onSellPriceAdjusted.accept(state.itemId, response.getRecommendedPrice());
		}
		else
		{
			// Keep the cancel nudge on the existing trade; manual mode never pushes a
			// replacement buy — the player picks the next item themselves.
			notifyPrompt(String.format("Margin gone on %s — consider cancelling", state.itemName), state.itemId);
		}
	}

	/**
	 * Manual-mode nudge to sell a just-completed buy. Ignorable: highlights the held item
	 * and surfaces a prompt without listing or buying anything for the player.
	 */
	public void promptSellCollectedBuy(int itemId, String itemName)
	{
		notifyPrompt(String.format("Bought %s — list it to sell", itemName), itemId);
		shownPrompts.put(itemId, PromptKind.LIST);
		onHighlightInventoryItem.accept(itemId);
	}

	/** Manual-mode nudge to collect the proceeds of a just-completed sell. */
	public void promptCollectSoldOffer(int itemId, String itemName)
	{
		notifyPrompt(String.format("Sold %s — collect from the GE", itemName), itemId);
		shownPrompts.put(itemId, PromptKind.COLLECT);
	}

	/** The item's sold offer was collected: its "collect from the GE" prompt no longer applies. */
	public void clearCollectPrompt(int itemId)
	{
		clearPrompt(itemId, PromptKind.COLLECT);
	}

	/** The item's bought stock was listed: its "list it to sell" prompt no longer applies. */
	public void clearListPrompt(int itemId)
	{
		clearPrompt(itemId, PromptKind.LIST);
	}

	/** The player dismissed the item from Active Flips: drop every prompt to sell it. */
	public void onFlipDismissed(int itemId)
	{
		shownPrompts.remove(itemId);
		onPromptCleared.accept(itemId);
		onClearInventoryItem.accept(itemId);
		trackedOffers.forEach((slot, state) ->
		{
			if (state.itemId == itemId && !state.isBuy)
			{
				clearTimer(slot);
			}
		});
	}

	private void clearPrompt(int itemId, PromptKind kind)
	{
		if (shownPrompts.remove(itemId, kind))
		{
			onPromptCleared.accept(itemId);
		}
	}

	/**
	 * Schedule adjustment timers for any live manual offer that lacks one — the manual
	 * counterpart to auto's ensure/reschedule pass, so an offer placed before this session
	 * (relog / plugin rebuild) still becomes eligible for a staleness prompt. An offer
	 * already past the initial check interval is deadlined for an immediate check.
	 */
	public void ensureTimersForLiveOffers()
	{
		long now = System.currentTimeMillis();
		for (OfferRecord offer : offerStore.liveOffers())
		{
			Integer slot = offer.getSlot();
			if (slot == null || offer.getState() == OfferState.FILLED || trackedOffers.containsKey(slot)
				|| offer.isDismissedSell())
			{
				continue;
			}
			long age = now - offer.getEffectiveLastActivityAtMillis();
			trackedOffers.put(slot, new OfferAdjustmentState(
				offer.getItemId(), offer.getItemName(), offer.isBuy(), slot,
				AutoRecommendService.loginCheckDeadlineMs(age, now), offer.getPrice()));
			log.debug("Manual adjustment timer ensured for {} (slot {}, age {}m)",
				offer.getItemName(), slot, age / 60000);
		}
	}

	private void handleBuyAdjustment(OfferAdjustmentState state, OfferRecord offer,
		FlipAdjustmentResponse response)
	{
		String msg = String.format("Rebuy %s at %s (was %s)",
			state.itemName,
			GpUtils.formatGPWithSuffix(response.getRecommendedPrice()),
			GpUtils.formatGPWithSuffix(offer.getPrice()));

		log.debug("Manual adjustment: {}", msg);

		long sellPrice = response.getBreakevenPrice() + 1;
		if (response.getCurrentMargin() != null && response.getCurrentMargin() > 0)
		{
			sellPrice = response.getRecommendedPrice() + response.getCurrentMargin();
		}
		FocusedFlip focus = FocusedFlip.forBuy(
			state.itemId, state.itemName,
			response.getRecommendedPrice(),
			offer.getTotalQuantity(),
			sellPrice,
			config.priceOffset());
		onFocusFlip.accept(focus, msg);

		onHighlightSlot.accept(state.geSlot, response.getRecommendedPrice());
	}

	private void handleSellAdjustment(OfferAdjustmentState state, OfferRecord offer,
		FlipAdjustmentResponse response)
	{
		String msg = String.format("Relist %s at %s (was %s)",
			state.itemName,
			GpUtils.formatGPWithSuffix(response.getRecommendedPrice()),
			GpUtils.formatGPWithSuffix(offer.getPrice()));

		log.debug("Manual adjustment: {}", msg);
		notifyPrompt(msg, state.itemId);
		onHighlightSlot.accept(state.geSlot, response.getRecommendedPrice());
		onHighlightInventoryItem.accept(state.itemId);
		onSellPriceAdjusted.accept(state.itemId, response.getRecommendedPrice());
	}

	private void notifyPrompt(String msg, int itemId)
	{
		shownPrompts.remove(itemId);
		onAdjustmentPrompt.accept(msg, itemId);
	}
}
