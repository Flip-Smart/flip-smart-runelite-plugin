package com.flipsmart;

import com.flipsmart.api.dto.Dtos.ActiveFlipsResponse;
import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.trading.OfferStore;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.ItemManager;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ActiveFlipTrackerTest
{
	private FlipSmartApiClient apiClient;
	private Client client;
	private ActiveFlipTracker tracker;
	private PlayerSession session;

	@Before
	public void setUp()
	{
		session = mock(PlayerSession.class);
		apiClient = mock(FlipSmartApiClient.class);
		client = mock(Client.class);
		ClientThread clientThread = mock(ClientThread.class);
		ItemManager itemManager = mock(ItemManager.class);
		OfferStore offerStore = new OfferStore();

		when(session.getRsn()).thenReturn("Zezima");
		when(itemManager.canonicalize(anyInt())).thenAnswer(inv -> inv.getArgument(0));
		when(apiClient.dismissActiveFlipAsync(anyInt(), any()))
			.thenReturn(CompletableFuture.completedFuture(true));
		// Inventory empty (no container) so getInventoryCountForItem returns 0.
		when(client.getItemContainer(anyInt())).thenReturn(null);

		tracker = new ActiveFlipTracker(session, apiClient, client, clientThread, itemManager, offerStore);
	}

	private GrandExchangeOffer liveSell(int itemId)
	{
		GrandExchangeOffer offer = mock(GrandExchangeOffer.class);
		when(offer.getState()).thenReturn(GrandExchangeOfferState.SELLING);
		when(offer.getItemId()).thenReturn(itemId);
		return offer;
	}

	@Test
	public void markItemSold_itemStillLiveInGeSlot_doesNotDismiss()
	{
		GrandExchangeOffer offer = liveSell(1234);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{ offer });

		tracker.markItemSold(1234);

		verify(apiClient, never()).dismissActiveFlipAsync(anyInt(), any());
	}

	@Test
	public void markItemSold_itemGoneEverywhere_dismisses()
	{
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{});

		tracker.markItemSold(1234);

		verify(apiClient, times(1)).dismissActiveFlipAsync(anyInt(), any());
	}

	private void activeFlipOnBackend(int itemId, int quantity)
	{
		ActiveFlip flip = new ActiveFlip();
		flip.setItemId(itemId);
		flip.setItemName("Gourmet impling jar");
		flip.setTotalQuantity(quantity);
		flip.setAverageBuyPrice(5178);
		ActiveFlipsResponse response = new ActiveFlipsResponse();
		response.setActiveFlips(Collections.singletonList(flip));
		when(apiClient.getActiveFlipsAsync(anyString())).thenReturn(CompletableFuture.completedFuture(response));
		when(session.getRsnSafe()).thenReturn(Optional.of("Zezima"));
		when(session.getCollectedItemIds()).thenReturn(Collections.emptySet());
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{});
	}

	@Test
	public void validation_fewerVisibleThanHeld_neverSyncsDown()
	{
		activeFlipOnBackend(11242, 4953);
		ItemContainer inventory = mock(ItemContainer.class);
		when(inventory.getItems()).thenReturn(new Item[]{ new Item(11242, 2750) });
		when(client.getItemContainer(anyInt())).thenReturn(inventory);

		tracker.validateInventoryQuantities();

		verify(apiClient, never()).syncActiveFlipAsync(anyInt(), any(), anyInt(), anyInt(), anyLong(), any());
	}
}
