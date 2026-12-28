package com.flipsmart;

import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.trading.RoundTripLedger;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.swing.SwingUtilities;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.ItemManager;

/**
 * Tracks the lifecycle of active flips: mark sold,
 * stale flip cleanup, and inventory quantity validation.
 */
@Slf4j
@Singleton
public class ActiveFlipTracker
{
	private static final int INVENTORY_CONTAINER_ID = 93;

	private final PlayerSession session;
	private final FlipSmartApiClient apiClient;
	private final Client client;
	private final ClientThread clientThread;
	private final ItemManager itemManager;
	private final OfferStore offerStore;
	private final RoundTripLedger roundTripLedger;

	@Setter
	private Runnable onActiveFlipsRefreshNeeded;

	@Inject
	public ActiveFlipTracker(
		PlayerSession session,
		FlipSmartApiClient apiClient,
		Client client,
		ClientThread clientThread,
		ItemManager itemManager,
		OfferStore offerStore,
		RoundTripLedger roundTripLedger)
	{
		this.session = session;
		this.apiClient = apiClient;
		this.client = client;
		this.clientThread = clientThread;
		this.itemManager = itemManager;
		this.offerStore = offerStore;
		this.roundTripLedger = roundTripLedger;
	}


	/**
	 * Mark an item as sold - removes it from the collected tracking. Never closes the flip:
	 * inventory and GE slots can't see the bank, so the backend closes it as sells pair.
	 */
	public void markItemSold(int itemId)
	{
		if (session.removeCollectedItem(itemId))
		{
			log.debug("Removed item {} from collected tracking (sold)", itemId);
		}
	}

	/**
	 * Get the count of a specific item in the player's inventory, without units kept from a dismissed flip.
	 * Uses canonicalize to match noted/placeholder variants of the same item.
	 */
	public int getInventoryCountForItem(int itemId)
	{
		return inventoryCounts().getOrDefault(itemManager.canonicalize(itemId), 0);
	}

	private Map<Integer, Integer> inventoryCounts()
	{
		Map<Integer, Integer> counts = heldCounts();
		counts.replaceAll(this::trackedCount);
		return counts;
	}

	/**
	 * How many of {@code count} held units belong to a flip. For an item the player has dismissed that
	 * is only what they bought since and have not listed; the rest is stock they chose to keep.
	 */
	public int trackedCount(int itemId, int count)
	{
		String rsn = session.getRsnSafe().orElse(null);
		if (roundTripLedger.dismissedCycle(rsn, itemId) == 0)
		{
			return count;
		}
		int bought = roundTripLedger.heldQuantity(rsn, itemId);
		for (OfferRecord offer : offerStore.liveOffers())
		{
			if (offer.getItemId() == itemId && !offer.isBuy() && !offer.isDismissed())
			{
				bought -= offer.getTotalQuantity() - offer.getFilledQuantity();
			}
		}
		return Math.max(0, Math.min(count, bought));
	}

	/**
	 * Count a buy of a dismissed item that filled and was collected on another device, which would
	 * otherwise pass for kept stock. Only assumed when the inventory covers the whole rest of the order.
	 */
	public void recordUnseenBuy(OfferRecord buy)
	{
		int itemId = buy.getItemId();
		String rsn = session.getRsnSafe().orElse(null);
		int missing = buy.getTotalQuantity() - buy.getFilledQuantity();
		if (!buy.isBuy() || buy.getSlot() == null || missing <= 0 || buy.getState() == OfferState.CANCELLED_PARTIAL
			|| roundTripLedger.dismissedCycle(rsn, itemId) == 0
			|| offerStore.forItem(itemId).stream().anyMatch(r -> r.getOfferId() == buy.getOfferId() && r.getState().isTerminal()))
		{
			return;
		}
		int held = heldCounts().getOrDefault(itemId, 0);
		if (held - trackedCount(itemId, held) >= missing)
		{
			roundTripLedger.recordFill(rsn, itemId, true, missing);
			roundTripLedger.recordBuyBasis(rsn, itemId, missing, buy.getPrice());
			offerStore.closeUnseen(buy.getOfferId(), System.currentTimeMillis());
			session.addCollectedItem(itemId, missing);
		}
	}

	private Map<Integer, Integer> heldCounts()
	{
		Map<Integer, Integer> counts = new HashMap<>();
		ItemContainer inventory = client.getItemContainer(INVENTORY_CONTAINER_ID);
		if (inventory != null)
		{
			for (Item item : inventory.getItems())
			{
				if (item.getId() > 0)
				{
					counts.merge(itemManager.canonicalize(item.getId()), item.getQuantity(), Integer::sum);
				}
			}
		}
		return counts;
	}

	/**
	 * Clean up stale active flips on the backend.
	 * Sends the list of item IDs that are "truly active" (in GE slots or inventory)
	 * to the API, which will mark all other active flips as closed.
	 */
	public void cleanupStaleActiveFlips()
	{
		clientThread.invokeLater(this::executeStaleFlipCleanup);
	}

	private void executeStaleFlipCleanup()
	{
		Set<Integer> activeItemIds = collectAllActiveItemIds();

		log.debug("Cleaning up stale flips - {} item IDs are truly active", activeItemIds.size());

		apiClient.cleanupStaleFlipsAsync(activeItemIds, session.getRsnSafe().orElse(null))
			.thenAccept(this::handleCleanupResult);
	}

	private Set<Integer> collectAllActiveItemIds()
	{
		Set<Integer> itemIds = new java.util.HashSet<>();
		for (OfferRecord offer : offerStore.liveOffers())
		{
			itemIds.add(offer.getItemId());
		}
		itemIds.addAll(session.getCollectedItemIds());

		// Also read directly from the game client's GE state as the definitive
		// source of truth. This protects against the race condition where the
		// offer store may not be fully populated from login burst events.
		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		if (offers != null)
		{
			int addedFromClient = 0;
			for (GrandExchangeOffer offer : offers)
			{
				if (offer != null && offer.getState() != GrandExchangeOfferState.EMPTY
					&& itemIds.add(offer.getItemId()))
				{
					addedFromClient++;
					log.debug("Cleanup safety: item {} found in GE client state but not in tracked offers",
						offer.getItemId());
				}
			}
			if (addedFromClient > 0)
			{
				log.warn("Cleanup safety caught {} items from client GE state that were missing from session tracking",
					addedFromClient);
			}
		}

		return itemIds;
	}

	private void handleCleanupResult(Boolean success)
	{
		if (Boolean.TRUE.equals(success))
		{
			log.debug("Stale flip cleanup completed successfully");
			if (onActiveFlipsRefreshNeeded != null)
			{
				SwingUtilities.invokeLater(onActiveFlipsRefreshNeeded);
			}
		}
	}

	/**
	 * Validate inventory quantities against active flips and sync down if needed.
	 * Must be called on client thread.
	 */
	public void validateInventoryQuantities()
	{
		String rsn = session.getRsnSafe().orElse(null);
		if (rsn == null)
		{
			return;
		}

		Map<Integer, Integer> totalItemCounts = getTotalItemCounts();

		apiClient.getActiveFlipsAsync(rsn).thenAccept(response -> {
			if (response == null || response.getActiveFlips() == null)
			{
				return;
			}

			for (ActiveFlip flip : response.getActiveFlips())
			{
				validateAndSyncFlipQuantity(flip, totalItemCounts, rsn);
			}
		}).exceptionally(e -> {
			log.debug("Failed to validate inventory quantities: {}", e.getMessage());
			return null;
		});
	}

	private void validateAndSyncFlipQuantity(ActiveFlip flip, Map<Integer, Integer> totalItemCounts, String rsn)
	{
		int itemId = flip.getItemId();
		int activeFlipQty = flip.getTotalQuantity();
		int actualQty = totalItemCounts.getOrDefault(itemId, 0);

		if (offerStore.hasLiveBuyOfferForItem(itemId))
		{
			log.debug("Skipping validation for {} - still in buy slot", flip.getItemName());
			return;
		}

		// Items in collectedItemIds are known to exist (e.g. in GE collect state after
		// a partial buy cancel) but haven't been counted by getTotalItemCounts which
		// only looks at inventory + sell slots. Don't dismiss or sync these.
		if (session.getCollectedItemIds().contains(itemId))
		{
			log.debug("Skipping validation for {} - item is in collected state", flip.getItemName());
			return;
		}

		if (actualQty < activeFlipQty)
		{
			// Inventory + GE slots can't see the bank, so a lower count is not proof of a sale.
			log.debug("Fewer {} visible ({} of {}) - not syncing down", flip.getItemName(), actualQty, activeFlipQty);
			return;
		}

		int difference = actualQty - activeFlipQty;
		if (difference < 10 && (activeFlipQty <= 0 || difference <= activeFlipQty * 0.1))
		{
			log.debug("Skipping validation for {} - difference of {} is not significant", flip.getItemName(), difference);
			return;
		}

		log.debug("Inventory quantity mismatch for {} - active flip shows {} but have {} (inv + sell slots). Syncing up.",
			flip.getItemName(), activeFlipQty, actualQty);

		int orderQty = flip.getOrderQuantity() > 0 ? flip.getOrderQuantity() : actualQty;
		apiClient.syncActiveFlipAsync(
			itemId,
			flip.getItemName(),
			actualQty,
			orderQty,
			flip.getAverageBuyPrice(),
			rsn
		);
	}

	private Map<Integer, Integer> getTotalItemCounts()
	{
		Map<Integer, Integer> counts = inventoryCounts();
		for (OfferRecord offer : offerStore.liveOffers())
		{
			if (!offer.isBuy() && !offer.isDismissed() && offer.getItemId() > 0)
			{
				int remainingInSlot = offer.getTotalQuantity() - offer.getFilledQuantity();
				if (remainingInSlot > 0)
				{
					counts.merge(offer.getItemId(), remainingInSlot, Integer::sum);
				}
			}
		}

		return counts;
	}
}
