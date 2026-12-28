package com.flipsmart;

import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.recommend.ActionStep;
import com.flipsmart.recommend.CollectOrigin;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.trading.RoundTripLedger;
import com.flipsmart.v9.V9FlipState;
import com.flipsmart.v9.V9FlipStateStore;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;

import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.game.ItemManager;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dismissing an Active Flip for an item the player keeps (rope bought for a quest) must remove its
 * card and its sell prompt for good, while a later buy of the same item is tracked as usual.
 */
public class DismissActiveFlipTest
{
	private static final int ROPE = 954;
	private static final String RSN = "Zezima";

	private final OfferStore store = new OfferStore();
	private final PlayerSession session = new PlayerSession();
	private final RoundTripLedger ledger = new RoundTripLedger();
	private final OfflineSyncService offlineSync = mock(OfflineSyncService.class);
	private final ManualAdjustmentTracker manual = mock(ManualAdjustmentTracker.class);
	private final AutoRecommendService auto = mock(AutoRecommendService.class);
	private final Client client = mock(Client.class);
	private final ItemManager itemManager = mock(ItemManager.class);
	private final ItemContainer inventory = mock(ItemContainer.class);
	private ActiveFlipTracker tracker;
	private FlipSmartPlugin plugin;

	@Before
	public void setUp() throws Exception
	{
		ClientThread clientThread = mock(ClientThread.class);
		doAnswer(inv ->
		{
			inv.<Runnable>getArgument(0).run();
			return null;
		}).when(clientThread).invokeLater(any(Runnable.class));

		session.setRsn(RSN);
		session.setDismissedCheck(store::isDismissed);
		plugin = new FlipSmartPlugin();
		inject("offerStore", store);
		inject("session", session);
		inject("roundTripLedger", ledger);
		inject("offlineSyncService", offlineSync);
		inject("manualAdjustmentTracker", manual);
		inject("autoRecommendService", auto);
		inject("clientThread", clientThread);
		inject("client", client);
		inject("itemManager", itemManager);
		when(itemManager.canonicalize(anyInt())).thenAnswer(inv -> inv.getArgument(0));
		when(client.getItemContainer(anyInt())).thenReturn(inventory);
		tracker = new ActiveFlipTracker(session, null, client, clientThread, itemManager, store);
		inject("activeFlipsSnapshotPushService", mock(ActiveFlipsSnapshotPushService.class));
		hold(2);
	}

	private void inject(String field, Object value) throws Exception
	{
		Field declared = FlipSmartPlugin.class.getDeclaredField(field);
		declared.setAccessible(true);
		declared.set(plugin, value);
	}

	private void hold(int quantity)
	{
		when(inventory.getItems()).thenReturn(new Item[]{ new Item(ROPE, quantity) });
		plugin.updateCashStack();
	}

	private void restart()
	{
		Gson gson = new Gson();
		List<OfferRecord> restored = gson.fromJson(gson.toJson(store.export()),
			new TypeToken<List<OfferRecord>>() { }.getType());
		store.importRecords(restored);
	}

	private void signal(int slot, GrandExchangeOfferState state, int filled, int total)
	{
		store.apply(new OfferSignal(slot, state, ROPE, "Rope", total, 100, filled, filled * 100L),
			System.currentTimeMillis());
	}

	private void buyAndCollect(int slot, int quantity)
	{
		signal(slot, GrandExchangeOfferState.BUYING, 0, quantity);
		signal(slot, GrandExchangeOfferState.BOUGHT, quantity, quantity);
		signal(slot, GrandExchangeOfferState.EMPTY, quantity, quantity);
		session.addCollectedItem(ROPE, quantity);
	}

	private int cards()
	{
		return plugin.getProjectedActiveFlips(null).size();
	}

	@Test
	public void dismissingHeldStockRemovesTheCardAndStopsTracking()
	{
		buyAndCollect(0, 2);
		assertEquals(1, cards());

		plugin.forgetFlip(ROPE, RSN);

		assertEquals(0, cards());
		assertFalse(session.getCollectedItemIds().contains(ROPE));
		verify(manual).onFlipDismissed(ROPE);
		verify(auto).onFlipDismissed(ROPE);
		verify(offlineSync).persistOfferState();
	}

	@Test
	public void heldStockIsNotPickedUpAgainAfterADismissal()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);

		session.addCollectedItem(ROPE, 2);
		session.addCollectedItem(ROPE, 2, CollectOrigin.COMPLETED_BUY, 1L);

		assertFalse(session.getCollectedItemIds().contains(ROPE));
		assertEquals(null, session.getCollectOrigin(ROPE));
	}

	@Test
	public void dismissingEndsTheScheduledRelistChecks() throws Exception
	{
		V9FlipStateStore ladders = new V9FlipStateStore(new Gson());
		V9FlipState state = new V9FlipState();
		state.setItemId(ROPE);
		ladders.put(state);
		inject("v9FlipStateStore", ladders);

		plugin.forgetFlip(ROPE, RSN);

		assertEquals(null, ladders.get(ROPE));
	}

	@Test
	public void aDismissalIsNotAppliedToAnotherAccount()
	{
		buyAndCollect(0, 2);

		plugin.forgetFlip(ROPE, "OtherAlt");

		assertEquals(1, cards());
	}

	@Test
	public void dismissalSurvivesASaveAndRestore()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);

		restart();

		assertTrue(store.isDismissed(ROPE));
		assertEquals(0, cards());
	}

	@Test
	public void collectingABuyDismissedWhileItWaitedInTheExchangeKeepsItDismissed()
	{
		signal(0, GrandExchangeOfferState.BUYING, 0, 2);
		signal(0, GrandExchangeOfferState.BOUGHT, 2, 2);
		plugin.forgetFlip(ROPE, RSN);

		signal(0, GrandExchangeOfferState.EMPTY, 2, 2);

		assertEquals(0, cards());
	}

	@Test
	public void placingANewBuyDoesNotBringTheOldStockBackUntilItFills() throws Exception
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);

		signal(1, GrandExchangeOfferState.BUYING, 0, 250);
		assertEquals(0, cards());

		signal(1, GrandExchangeOfferState.BOUGHT, 250, 250);
		signal(1, GrandExchangeOfferState.EMPTY, 250, 250);
		session.addCollectedItem(ROPE, 250);
		hold(252);

		assertEquals(1, cards());
		assertTrue(session.getCollectedItemIds().contains(ROPE));
	}

	@Test
	public void unitsKeptAfterADismissalStayOutOfTheNextFlip()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);
		restart();

		signal(1, GrandExchangeOfferState.BUYING, 0, 250);
		signal(1, GrandExchangeOfferState.BUYING, 1, 250);
		assertEquals("the first fill is still in the Exchange", 0, cards());

		signal(1, GrandExchangeOfferState.BOUGHT, 250, 250);
		signal(1, GrandExchangeOfferState.EMPTY, 250, 250);
		hold(252);
		assertEquals(250, plugin.getProjectedActiveFlips(null).get(0).getTotalQuantity());
		assertEquals(250, tracker.getInventoryCountForItem(ROPE));

		hold(2);
		assertEquals("the flip is sold, the kept units remain", 0, cards());
	}

	@Test
	public void keptUnitsFollowTheInventoryUntilTheItemIsOrderedAgain()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);

		hold(5);
		assertEquals(5, store.keptQuantity(ROPE));
		hold(3);
		assertEquals(3, store.keptQuantity(ROPE));

		signal(1, GrandExchangeOfferState.BUYING, 0, 10);
		hold(1);
		assertEquals("used up", 1, store.keptQuantity(ROPE));
		hold(11);
		assertEquals("new stock is not kept stock", 1, store.keptQuantity(ROPE));
	}

	@Test
	public void listingADismissedItemKeepsItDismissed()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);

		signal(1, GrandExchangeOfferState.SELLING, 0, 2);
		assertEquals(0, cards());
		assertTrue(store.bySlot(1).isDismissedSell());

		signal(2, GrandExchangeOfferState.BUYING, 0, 10);
		signal(2, GrandExchangeOfferState.BOUGHT, 10, 10);
		signal(3, GrandExchangeOfferState.SELLING, 0, 10);
		assertFalse("a sell of the new flip is tracked", store.bySlot(3).isDismissed());
		assertEquals(1, cards());
	}

	@Test
	public void anOpenBuyIsTrackedAgainWhenItBuysMore() throws Exception
	{
		signal(0, GrandExchangeOfferState.BUYING, 0, 10);
		signal(0, GrandExchangeOfferState.BUYING, 2, 10);
		plugin.forgetFlip(ROPE, RSN);
		assertEquals(0, cards());

		signal(0, GrandExchangeOfferState.BUYING, 5, 10);
		hold(5);

		assertEquals(1, cards());
		assertEquals("the 2 kept units stay out", 3, plugin.getProjectedActiveFlips(null).get(0).getTotalQuantity());
	}

	@Test
	public void dismissingAListedItemRemovesItsCardAndCancellingItDoesNotBringItBack()
	{
		buyAndCollect(0, 2);
		signal(1, GrandExchangeOfferState.SELLING, 0, 2);
		assertEquals(1, cards());

		plugin.forgetFlip(ROPE, RSN);
		assertEquals(0, cards());

		signal(1, GrandExchangeOfferState.CANCELLED_SELL, 0, 2);
		session.addCollectedItem(ROPE, 2);
		assertEquals(0, cards());
		assertFalse(session.getCollectedItemIds().contains(ROPE));
	}

	@Test
	public void dismissingClosesTheRoundTripSoTheNextFlipStartsItsOwn()
	{
		int first = ledger.recordFill(RSN, ROPE, true, 2);
		plugin.forgetFlip(ROPE, RSN);

		assertEquals(0, ledger.heldQuantity(RSN, ROPE));
		assertEquals(first + 1, (int) ledger.recordFill(RSN, ROPE, true, 250));
		assertEquals(first + 1, (int) ledger.recordFill(RSN, ROPE, false, 250));
		assertEquals(first + 2, (int) ledger.recordFill(RSN, ROPE, true, 1));
	}

	@Test
	public void autoStopsPromptingTheSellOnceDismissed()
	{
		FlipSmartPlugin host = mock(FlipSmartPlugin.class);
		when(host.getSession()).thenReturn(session);
		when(host.isClientThread()).thenReturn(true);
		when(host.getApiClient()).thenReturn(mock(FlipSmartApiClient.class));
		when(host.getInventoryCountForItem(ROPE)).thenReturn(2);
		when(host.getFilledGESlotCount()).thenReturn(7);
		when(host.calculateCompetitiveness(any())).thenReturn(FlipSmartPlugin.OfferCompetitiveness.UNCOMPETITIVE);
		when(host.geActiveItemIds()).thenReturn(Collections.singleton(ROPE));
		AutoRecommendService service = new AutoRecommendService(mock(FlipSmartConfig.class), host, store);
		FlipRecommendation next = new FlipRecommendation();
		next.setItemId(21);
		next.setItemName("Next flip");
		next.setRecommendedBuyPrice(100);
		next.setRecommendedSellPrice(200);
		next.setRecommendedQuantity(10);
		service.start(Collections.singletonList(next));
		buyAndCollect(0, 2);
		session.setRecommendedPrice(ROPE, 85);
		service.resolveAndApply(-1);
		assertEquals(ActionStep.LIST, service.getLastAppliedDecision().getStep());

		plugin.forgetFlip(ROPE, RSN);
		service.onFlipDismissed(ROPE);

		assertEquals(ActionStep.PLACE_BUY, service.getLastAppliedDecision().getStep());
		assertEquals(21, service.getLastAppliedDecision().getItemId());

		buyAndCollect(0, 2);
		signal(1, GrandExchangeOfferState.SELLING, 0, 2);
		service.addToStaleQueue(store.bySlot(1));
		assertEquals(1, service.staleOfferCount());
		plugin.forgetFlip(ROPE, RSN);
		service.onFlipDismissed(ROPE);
		service.addToStaleQueue(store.bySlot(1));
		assertEquals("a dismissed listing is never offered for a reprice", 0, service.staleOfferCount());
	}
}
