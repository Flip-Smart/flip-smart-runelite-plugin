package com.flipsmart;

import com.flipsmart.api.dto.Dtos.FlipAdjustmentResponse;
import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.recommend.ActionStep;
import com.flipsmart.recommend.CollectOrigin;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.trading.RoundTripLedger;
import com.flipsmart.trading.TransactionLogger;
import com.flipsmart.v9.V9FlipState;
import com.flipsmart.v9.V9FlipStateStore;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
	private final ConfigManager config = mock(ConfigManager.class);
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
		plugin = new FlipSmartPlugin();
		session.setDismissedCheck(plugin::isDismissed);
		store.setDismissedCheck(plugin::isDismissed);
		FlipSmartApiClient api = mock(FlipSmartApiClient.class);
		when(api.recordTransactionAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
		store.addListener(new TransactionLogger(api, session, ledger)::onOfferEvent);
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
		tracker = new ActiveFlipTracker(session, null, client, clientThread, itemManager, store, ledger);
		inject("activeFlipTracker", tracker);
		inject("configManager", config);
		inject("gson", new Gson());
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
		java.util.Map<Integer, RoundTripLedger.Entry> entries = gson.fromJson(gson.toJson(ledger.export(RSN)),
			new TypeToken<java.util.Map<Integer, RoundTripLedger.Entry>>() { }.getType());
		ledger.clear();
		ledger.importState(RSN, entries);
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

	private int trackedQuantity()
	{
		return plugin.getProjectedActiveFlips(null).get(0).getTotalQuantity();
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
		verify(config).unsetConfiguration("flipsmart", "v9FlipState_" + RSN);
	}

	@Test
	public void dismissingDropsTheItemsSavedSellPrice()
	{
		session.setRecommendedPrice(ROPE, 85);

		plugin.forgetFlip(ROPE, RSN);

		assertEquals(null, session.getRecommendedPrice(ROPE));
	}

	@Test
	public void theDismissalEndsOnceThePlayerOwnsNoneOfTheItem()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);
		ledger.capHeld(RSN, Collections.singletonMap(ROPE, 2L));
		assertTrue(plugin.isDismissed(ROPE));

		ledger.capHeld(RSN, Collections.emptyMap());

		assertFalse(plugin.isDismissed(ROPE));
	}

	@Test
	public void theExchangeHighlightSkipsADismissedListing() throws Exception
	{
		GrandExchangeSlotOverlay overlay = mock(GrandExchangeSlotOverlay.class);
		inject("geSlotOverlay", overlay);
		signal(0, GrandExchangeOfferState.SELLING, 0, 100);
		plugin.forgetFlip(ROPE, RSN);
		plugin.highlightSlotForItem(ROPE);
		verify(overlay, never()).setAdjustmentHighlight(anyInt());

		signal(1, GrandExchangeOfferState.BUYING, 0, 250);
		plugin.highlightSlotForItem(ROPE);
		verify(overlay).setAdjustmentHighlight(1);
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

		assertTrue(plugin.isDismissed(ROPE));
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
		assertEquals("the unit just bought is still in the Exchange", 0, cards());

		signal(1, GrandExchangeOfferState.BOUGHT, 250, 250);
		signal(1, GrandExchangeOfferState.EMPTY, 250, 250);
		hold(252);
		assertEquals(250, trackedQuantity());
		assertEquals(250, tracker.getInventoryCountForItem(ROPE));

		signal(1, GrandExchangeOfferState.SELLING, 0, 250);
		signal(1, GrandExchangeOfferState.SOLD, 250, 250);
		signal(1, GrandExchangeOfferState.EMPTY, 250, 250);
		hold(2);
		assertEquals("the flip is sold, the kept units remain", 0, cards());
	}

	@Test
	public void keptUnitsStayOutWhenTheyWereBankedOrListed()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);
		hold(0);
		signal(1, GrandExchangeOfferState.BUYING, 0, 250);
		signal(1, GrandExchangeOfferState.BOUGHT, 250, 250);
		signal(1, GrandExchangeOfferState.EMPTY, 250, 250);
		hold(250);
		assertEquals(250, trackedQuantity());
		hold(252);
		assertEquals("withdrawn from the bank", 250, trackedQuantity());

		signal(2, GrandExchangeOfferState.SELLING, 0, 250);
		hold(2);
		assertEquals("the kept units are not what is left to list", 0, tracker.getInventoryCountForItem(ROPE));
		signal(2, GrandExchangeOfferState.SOLD, 250, 250);
		signal(2, GrandExchangeOfferState.EMPTY, 250, 250);
		assertEquals(0, cards());
	}

	@Test
	public void anOldDismissedListingStaysApartFromTheNextFlip() throws Exception
	{
		buyAndCollect(0, 100);
		signal(1, GrandExchangeOfferState.SELLING, 0, 100);
		hold(0);
		plugin.forgetFlip(ROPE, RSN);

		buyAndCollect(0, 250);
		hold(250);
		assertFalse("the new stock can be listed", store.hasActiveSellOfferForItem(ROPE));
		assertEquals("no relist check runs on it", null, call(plugin, "findLiveOfferForItem", ROPE));
		assertEquals(null, call(new AutoRecommendService(mock(FlipSmartConfig.class), plugin, store), "findTrackedSellOffer", ROPE));
		assertEquals("it is not stock of the new flip", 250,
			(int) ((java.util.Map<?, Integer>) call(tracker, "getTotalItemCounts")).get(ROPE));
		assertEquals(250, trackedQuantity());

		signal(1, GrandExchangeOfferState.CANCELLED_SELL, 0, 100);
		hold(350);
		assertEquals(250, trackedQuantity());
	}

	private static Object call(Object target, String method, Object... args) throws Exception
	{
		for (Method m : target.getClass().getDeclaredMethods())
		{
			if (m.getName().equals(method))
			{
				m.setAccessible(true);
				return m.invoke(target, args);
			}
		}
		throw new NoSuchMethodException(method);
	}

	@Test
	public void cancellingADismissedBuyDoesNotStartRelistChecks() throws Exception
	{
		V9FlipStateStore ladders = new V9FlipStateStore(new Gson());
		FlipSmartConfig settings = mock(FlipSmartConfig.class);
		when(settings.flipTimeframe()).thenReturn(FlipSmartConfig.FlipTimeframe.TWO_HOURS);
		inject("v9FlipStateStore", ladders);
		inject("config", settings);
		signal(0, GrandExchangeOfferState.BUYING, 2, 10);
		plugin.forgetFlip(ROPE, RSN);
		call(plugin, "captureV9BuyBasis", ROPE, 2, 200L, GrandExchangeOfferState.CANCELLED_BUY);
		assertEquals(null, ladders.get(ROPE));

		signal(0, GrandExchangeOfferState.BOUGHT, 10, 10);
		call(plugin, "captureV9BuyBasis", ROPE, 10, 1000L, GrandExchangeOfferState.BOUGHT);
		assertEquals(ROPE, ladders.get(ROPE).getItemId());
	}

	@Test
	public void autoIgnoresAPriceCheckAnsweredAfterTheDismissal() throws Exception
	{
		buyAndCollect(0, 2);
		signal(1, GrandExchangeOfferState.SELLING, 0, 2);
		OfferRecord listed = store.bySlot(1);
		plugin.forgetFlip(ROPE, RSN);
		FlipAdjustmentResponse relist = mock(FlipAdjustmentResponse.class);

		call(new AutoRecommendService(mock(FlipSmartConfig.class), plugin, store),
			"handleSellAdjustmentResponse", null, listed, relist);

		verifyNoInteractions(relist);
	}

	/** As the login sync leaves an order whose slot is gone: collected, with only the fills it had seen. */
	private void buyAndDropFromExchange(OfferRecord order)
	{
		store.importRecords(Collections.singletonList(order.withState(OfferState.COLLECTED, 1L)));
	}

	private OfferRecord openBuy()
	{
		return store.liveOffers().stream().filter(OfferRecord::isBuy).findFirst().get();
	}

	@Test
	public void aRebuyCollectedOnAnotherDeviceIsTrackedAtItsOwnPrice()
	{
		buyAndCollect(0, 2);
		plugin.forgetFlip(ROPE, RSN);
		store.apply(new OfferSignal(1, GrandExchangeOfferState.BUYING, ROPE, "Rope", 250, 500, 0, 0), 1L);
		OfferRecord order = openBuy();
		buyAndDropFromExchange(order);

		tracker.recordUnseenBuy(order);
		assertEquals("the kept units alone are not the order", 0, cards());

		hold(252);
		tracker.recordUnseenBuy(order);

		assertEquals(250, trackedQuantity());
		assertEquals(500, plugin.getProjectedActiveFlips(null).get(0).getAverageBuyPrice());
	}

	@Test
	public void theRestOfADismissedBuyCollectedOnAnotherDeviceIsTracked()
	{
		signal(0, GrandExchangeOfferState.BUYING, 0, 10);
		signal(0, GrandExchangeOfferState.BUYING, 2, 10);
		plugin.forgetFlip(ROPE, RSN);
		OfferRecord order = openBuy();
		buyAndDropFromExchange(order);
		hold(10);

		tracker.recordUnseenBuy(order);

		assertEquals(8, trackedQuantity());
	}

	@Test
	public void aCancelledBuyIsNeverTakenForAnUnseenOne()
	{
		signal(0, GrandExchangeOfferState.BUYING, 0, 4);
		signal(0, GrandExchangeOfferState.CANCELLED_BUY, 2, 4);
		OfferRecord order = openBuy();
		plugin.forgetFlip(ROPE, RSN);
		hold(4);

		tracker.recordUnseenBuy(order);

		assertEquals(0, cards());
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

		signal(0, GrandExchangeOfferState.BOUGHT, 10, 10);
		signal(0, GrandExchangeOfferState.EMPTY, 10, 10);
		hold(10);

		assertEquals(1, cards());
		assertEquals("the 2 kept units stay out", 8, trackedQuantity());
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
