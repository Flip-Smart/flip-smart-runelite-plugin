package com.flipsmart;

import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.trading.TransactionLogger;
import com.google.gson.Gson;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.ItemComposition;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.game.ItemManager;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.mockito.ArgumentCaptor;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class OfflineSyncPersistenceTest
{
	private static final String CONFIG_GROUP = "flipsmart";
	private static final String SYNC_MARKER_ZEZIMA = "offlineSyncAt_Zezima";
	private static final String NEXT_OFFER_ID_MARKER_ZEZIMA = "nextOfferId_Zezima";
	/** Prior-sync wall-clock: records with later activity count as fresh offline fills. */
	private static final String PRIOR_SYNC_AT = "500";

	private PlayerSession session;
	private ConfigManager configManager;
	private Client client;
	private ClientThread clientThread;
	private GEHistoryService geHistoryService;
	private OfferStore store;
	private ActiveFlipTracker activeFlipTracker;
	private OfflineSyncService service;
	private com.flipsmart.trading.RoundTripLedger ledger;
	private TransactionLogger transactionLogger;
	private ItemManager itemManager;
	private Map<String, String> configStore;
	/** Per-account (RuneLite RS profile) config, kept apart from the profile-wide store. */
	private Map<String, String> rsProfileStore;
	/** Retries the last scheduled sync spent waiting before it resolved. */
	private int pollsElapsed;
	/**
	 * Fake clock the deferral harness advances per retry. ClientThread re-runs a deferred task on
	 * every invoke() — per client callback, NOT per game tick — so retries are far cheaper than
	 * 600ms apart. 20ms models the >15-per-second rate observed in live QA.
	 */
	private long fakeNow = 1_000_000L;
	private static final long POLL_INTERVAL_MS = 20L;

	@Before
	public void setUp()
	{
		session = mock(PlayerSession.class);
		configManager = mock(ConfigManager.class);
		client = mock(Client.class);
		clientThread = mock(ClientThread.class);
		geHistoryService = mock(GEHistoryService.class);
		store = new OfferStore();
		configStore = new HashMap<>();
		rsProfileStore = new HashMap<>();

		when(session.getCollectedItemIds()).thenReturn(Collections.emptySet());

		doAnswer(inv -> {
			configStore.put(inv.getArgument(1), inv.getArgument(2));
			return null;
		}).when(configManager).setConfiguration(eq(CONFIG_GROUP), anyString(), any());

		doAnswer(inv -> {
			configStore.remove(inv.<String>getArgument(1));
			return null;
		}).when(configManager).unsetConfiguration(eq(CONFIG_GROUP), anyString());

		when(configManager.getConfiguration(eq(CONFIG_GROUP), anyString()))
			.thenAnswer(inv -> configStore.get(inv.<String>getArgument(1)));
		when(configManager.getRSProfileConfiguration(eq(CONFIG_GROUP), anyString()))
			.thenAnswer(inv -> rsProfileStore.get(inv.<String>getArgument(1)));

		// Execute clientThread.invokeLater runnables synchronously so tests can verify
		// side-effects that happen inside the callback.
		doAnswer(inv -> {
			inv.<Runnable>getArgument(0).run();
			return null;
		}).when(clientThread).invokeLater(any(Runnable.class));

		// The BooleanSupplier overload is the client's defer-and-retry contract: re-run until it
		// returns true. Driving it to completion here keeps every existing test synchronous while
		// letting the deferral tests below see how long a sync actually waited.
		doAnswer(inv -> {
			java.util.function.BooleanSupplier poll = inv.getArgument(0);
			pollsElapsed = 0;
			while (!poll.getAsBoolean())
			{
				pollsElapsed++;
				fakeNow += POLL_INTERVAL_MS;
			}
			return null;
		}).when(clientThread).invokeLater(any(java.util.function.BooleanSupplier.class));

		ledger = new com.flipsmart.trading.RoundTripLedger();
		activeFlipTracker = mock(ActiveFlipTracker.class);
		itemManager = mock(ItemManager.class);
		transactionLogger = mock(TransactionLogger.class);

		service = new OfflineSyncService(
			session,
			configManager,
			new Gson(),
			client,
			clientThread,
			activeFlipTracker,
			geHistoryService,
			store,
			itemManager,
			ledger,
			transactionLogger);
		service.clock = () -> fakeNow;
	}

	/**
	 * Stage a completed offline sell for {@code itemId}: persisted, then cleared from the store as
	 * a fresh login would leave it. The record is non-terminal with no live slot, so a reconcile
	 * must classify it as an offline fill.
	 */
	private void stageCompletedOfflineSell(int itemId)
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		store.apply(sig(0, GrandExchangeOfferState.SELLING, itemId, 0, 10), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.SOLD, itemId, 10, 10), 2000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());
	}

	/**
	 * A collected entry that has lost its backing is dropped silently.
	 *
	 * <p>Registering a History backfill here bypassed the reconciler's freshness cutoff
	 * entirely, so records it had just routed to staleHistory as already-known were
	 * prompted for anyway — and on every login, because a set pruned to empty never
	 * cleared its own persisted blob.</p>
	 */
	/**
	 * A sell that completed while offline and whose GE slot is gone at login is offline-collected —
	 * it never reaches the live fill path. It must still emit a live FILL so the completed flip is
	 * recorded without depending on the player opening the History tab.
	 */
	@Test
	public void offlineCollectedSellEmitsLiveFill()
	{
		stageCompletedOfflineSell(385);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		ArgumentCaptor<OfferRecord> cap = ArgumentCaptor.forClass(OfferRecord.class);
		verify(transactionLogger, times(1)).recordOfflineSellFill(cap.capture());
		OfferRecord emitted = cap.getValue();
		assertFalse("must be a sell", emitted.isBuy());
		assertEquals(385, emitted.getItemId());
		assertEquals(10, emitted.getFilledQuantity());
	}

	@Test
	public void prunedCollectedItemDoesNotRegisterHistoryBackfill()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.getCollectedItemIds())
			.thenReturn(new java.util.HashSet<>(Collections.singletonList(4151)));
		when(activeFlipTracker.getInventoryCountForItem(4151)).thenReturn(0);

		assertEquals(1, service.pruneStaleCollectedItems());

		verify(session, times(1)).removeCollectedItem(4151);
		verify(geHistoryService, never()).registerOfflineFill(4151);
	}

	/**
	 * The collected set is derived, not persisted: rebuilt from the persisted offer records
	 * capped by what the player actually still holds, and never written to config.
	 */
	@Test
	public void collectedSetIsRebuiltFromPersistedOffersAndNeverWrittenToConfig()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		configStore.put(SYNC_MARKER_ZEZIMA, PRIOR_SYNC_AT);
		// Bought 10, but only 3 remain — the rest were sold or used while offline.
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(3);

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 4824, 0, 10), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);

		service.persistOfferState();
		store.importRecords(Collections.emptyList()); // fresh login
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		// Capped at the live inventory, not the 10 originally bought — the config-backed
		// restore would have replayed the stale figure recorded at collect time.
		verify(session, times(1)).addCollectedItem(4824, 3);

		assertFalse("collected IDs must not be persisted", configStore.containsKey("collectedItems_Zezima"));
		assertFalse("collected quantities must not be persisted", configStore.containsKey("collectedQuantities_Zezima"));
		assertFalse("collected savedAt must not be persisted", configStore.containsKey("collectedItemsSavedAt_Zezima"));
	}

	@Test
	public void dismissedStockIsNotRebuiltIntoCollectedSet()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(10);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);
		store.dismiss(4824);

		service.persistOfferState();
		store.importRecords(Collections.emptyList()); // fresh login
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		verify(session, never()).addCollectedItem(eq(4824), anyInt());
	}

	/** Ordered again after a dismissal, then filled and collected on another device. */
	@Test
	public void aRebuyCollectedOfflineIsTrackedAgain()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(250);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 4824, 10, 10), 2000L);
		store.dismiss(4824);
		store.apply(sig(1, GrandExchangeOfferState.BUYING, 4824, 0, 250), 3000L);
		service.persistOfferState();
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertFalse(store.isDismissed(4824));
		verify(session).addCollectedItem(4824, 250);
	}

	@Test
	public void recordsOfKeptStockOutliveTheRetentionWindow()
	{
		when(session.getRsn()).thenReturn("Zezima");
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 4824, 10, 10), 2000L);
		store.dismiss(4824);
		long later = 2000L + OfflineSyncService.TERMINAL_HISTORY_RETENTION_MS + 1;

		store.observeInventory(Collections.singletonMap(4824, 10));
		assertEquals(1, service.retainRecentTerminalHistory(store.export(), later).size());

		store.observeInventory(Collections.emptyMap());
		assertEquals(0, service.retainRecentTerminalHistory(store.export(), later).size());
	}

	/**
	 * A partially-filled buy still sitting in its GE slot has NOT been collected — those fills are
	 * in the Exchange, not the inventory. It must not contribute to the collected set even when the
	 * player holds units of that item for unrelated reasons (supplies, an earlier flip), or the
	 * rebuild strands exactly the phantom sell prompt this change exists to remove.
	 *
	 * <p>Found during in-game QA on a live 28924 partial-fill.</p>
	 */
	@Test
	public void reattachedLiveBuyIsNotRebuiltIntoCollectedSet()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		configStore.put(SYNC_MARKER_ZEZIMA, PRIOR_SYNC_AT);
		when(activeFlipTracker.getInventoryCountForItem(28924)).thenReturn(7);

		// A partial-fill buy that is still live in slot 0 when we log back in.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 28924, 20, 100), 2000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());

		// Built before the outer stubbing calls — these helpers stub inner mocks, and Mockito
		// rejects a when() that lands inside an in-progress one.
		ItemComposition comp = itemComp("i28924");
		GrandExchangeOffer live = geOffer(28924, GrandExchangeOfferState.BUYING, 100, 100);
		when(itemManager.getItemComposition(28924)).thenReturn(comp);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{live});

		service.syncOfflineFills();

		verify(session, never()).addCollectedItem(eq(28924), anyInt());
	}

	/**
	 * When the GE snapshot is unreadable at preload, an offline-collected record must be carried
	 * into the store unchanged rather than dropped.
	 *
	 * <p>It is non-terminal, so {@code retainRecentTerminalHistory} will not pick it up, and
	 * {@code importRecords} replaces the store wholesale — omitting it drops the record, and the
	 * persist that follows writes the truncated set back over the saved blob. That erases the cost
	 * basis of a position the player still holds, and because the collected set is now derived from
	 * these records, it erases the position from Active Flips too.</p>
	 *
	 * <p>Found during in-game QA: a 10,329-unit snape grass (231) buy disappeared after one login
	 * where the slots were not yet loaded.</p>
	 */
	@Test
	public void offlineCollectedRecordSurvivesPreloadWhenSlotsUnreadable()
	{
		when(session.getRsn()).thenReturn("Zezima");

		// A filled buy that is gone from its slot, persisted from the previous session.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 231, 0, 10329), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 231, 10329, 10329), 2000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());

		// GE snapshot not loaded yet — the state this regression needs.
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.preloadPersistedOffers();

		boolean survived = false;
		for (OfferRecord r : store.export())
		{
			if (r.getItemId() == 231 && r.getFilledQuantity() == 10329)
			{
				survived = true;
			}
		}
		assertTrue("offline-collected record must survive an unreadable-slot preload", survived);

		// And the persist that follows must not write a set that has lost it.
		service.persistOfferState();
		boolean stillPersisted = false;
		for (OfferRecord r : service.loadPersistedOfferRecords())
		{
			if (r.getItemId() == 231 && r.getFilledQuantity() == 10329)
			{
				stillPersisted = true;
			}
		}
		assertTrue("record must remain in the persisted blob", stillPersisted);
	}

	/** Blobs written by an older client are cleaned up rather than left orphaned. */
	@Test
	public void legacyCollectedConfigKeysAreRemovedOnSync()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		configStore.put("collectedItems_Zezima", "[4151]");
		configStore.put("collectedQuantities_Zezima", "{\"4151\":5}");
		configStore.put("collectedItemsSavedAt_Zezima", "1700000000000");
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertFalse(configStore.containsKey("collectedItems_Zezima"));
		assertFalse(configStore.containsKey("collectedQuantities_Zezima"));
		assertFalse(configStore.containsKey("collectedItemsSavedAt_Zezima"));
	}

	@Test
	public void nextOfferIdSurvivesARestartThatPrunesTheRecordsBackingIt()
	{
		// The counter is derived from the records the store imports, and retention pruning drops
		// the oldest terminal ones. Across a restart that let it fall back and remint an id the
		// backend still holds fills under, so the high-water mark is persisted separately.
		when(session.getRsn()).thenReturn("Zezima");
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		store.apply(sig(1, GrandExchangeOfferState.BUYING, 5678, 0, 10), 1000L);
		long highWater = store.nextOfferId();

		service.persistOfferState();
		assertTrue("high-water offer id key written", configStore.containsKey(NEXT_OFFER_ID_MARKER_ZEZIMA));

		// A restart with an empty store, as if every record had aged out of retention.
		OfferStore restarted = new OfferStore();
		restarted.raiseNextOfferId(Long.parseLong(configStore.get(NEXT_OFFER_ID_MARKER_ZEZIMA)));
		assertEquals("counter must not fall back below what was already issued",
			highWater, restarted.nextOfferId());
	}

	@Test
	public void transientlyEmptyStoreDoesNotClobberTheHighWaterOfferId()
	{
		// persistOfferState runs during the logout/hop transition, where the store is empty and
		// its counter reads 1. Writing that erased the mark — and the mark is the only surviving
		// record of ids whose offers have aged out of retention, so it is precisely the case the
		// persistence exists for. Caught in-game: the key was written as 1 against persisted
		// records topping out at offerId 22.
		when(session.getRsn()).thenReturn("Zezima");
		configStore.put(NEXT_OFFER_ID_MARKER_ZEZIMA, "60");

		service.persistOfferState();

		assertEquals("an empty store must never lower the mark",
			"60", configStore.get(NEXT_OFFER_ID_MARKER_ZEZIMA));
	}

	@Test
	public void preloadSeedsTheCounterFromTheClockSoALaggingMarkCannotRemint()
	{
		// The saved mark only reaches disk on RuneLite's lazy config flush, so a crash, force-quit
		// or hop can leave it behind ids this client already sent to the backend. Seeding from the
		// clock puts every login's ids above every earlier login's, whatever the mark says.
		when(session.getRsn()).thenReturn("Zezima");
		configStore.put(NEXT_OFFER_ID_MARKER_ZEZIMA, "60");
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		store.apply(sig(1, GrandExchangeOfferState.BUYING, 5678, 0, 10), 1000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());

		service.preloadPersistedOffers();
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), fakeNow);

		assertTrue("an id minted after preload must not sit under the clock",
			store.bySlot(0).getOfferId() >= fakeNow);
	}

	@Test
	public void preloadSeedsFromTheClockEvenWithNoPersistedRecords()
	{
		// A first login, or one after every record aged out, takes preload's early return. That
		// path must seed too, or it mints from 1.
		when(session.getRsn()).thenReturn("Zezima");

		service.preloadPersistedOffers();

		assertTrue(store.nextOfferId() >= fakeNow);
	}

	@Test
	public void aSavedMarkAboveTheClockStillWins()
	{
		// Seeding only ever raises. A mark ahead of the clock (a clock set back, or ids from a
		// faster-running device) must not be lowered to it.
		when(session.getRsn()).thenReturn("Zezima");
		long mark = fakeNow * 5;
		configStore.put(NEXT_OFFER_ID_MARKER_ZEZIMA, Long.toString(mark));
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());

		service.preloadPersistedOffers();

		assertTrue(store.nextOfferId() >= mark);
	}

	@Test
	public void aSavedMarkIsHonouredEvenWhenNoRecordsSurvive()
	{
		// Records can all age out of retention while the mark survives — the case the mark exists
		// for. Preload's early return for an empty record set must still apply it, or a clock that
		// has fallen behind the mark would re-mint ids the mark was protecting.
		when(session.getRsn()).thenReturn("Zezima");
		long mark = fakeNow * 5;
		configStore.put(NEXT_OFFER_ID_MARKER_ZEZIMA, Long.toString(mark));

		service.preloadPersistedOffers();

		assertTrue(store.nextOfferId() >= mark);
	}

	@Test
	public void unparseableOrAbsentNextOfferIdIsIgnoredRatherThanThrowing()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		// Absent, blank and corrupt are all handled by one parse rather than separate branches,
		// so each shape needs to survive it.
		for (String stored : new String[]{"not-a-number", "", "   "})
		{
			configStore.put(NEXT_OFFER_ID_MARKER_ZEZIMA, stored);
			service.syncOfflineFills();
			assertTrue("a mark of '" + stored + "' must not break the sync", store.nextOfferId() >= 1);
		}
	}

	@Test
	public void flipFinderSourced_persistsAndRestoresAcrossRestart()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.getFlipFinderSourcedItems())
			.thenReturn(new java.util.HashSet<>(java.util.Arrays.asList(100, 200)));

		service.persistOfferState();
		assertTrue("Flip Finder-sourced set key written",
			configStore.containsKey("flipFinderSourced_Zezima"));

		// A restart: restore reads the persisted set back into the session.
		service.restoreFlipFinderSourcedItems();
		verify(session).restoreFlipFinderSourced(
			eq(new java.util.HashSet<>(java.util.Arrays.asList(100, 200))), org.mockito.ArgumentMatchers.anyLong());
	}

	@Test
	public void flipFinderSourced_emptySetDoesNotWipePersistedData()
	{
		when(session.getRsn()).thenReturn("Zezima");
		configStore.put("flipFinderSourced_Zezima", "[100,200]");
		when(session.getFlipFinderSourcedItems()).thenReturn(Collections.emptySet());

		// A transient empty set during logout must not erase the saved data.
		service.persistOfferState();
		assertEquals("[100,200]", configStore.get("flipFinderSourced_Zezima"));
	}

	@Test
	public void persistThenLoad_roundTripsOfferRecordsByOfferId()
	{
		when(session.getRsn()).thenReturn("Zezima");

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		store.apply(sig(1, GrandExchangeOfferState.BOUGHT, 5678, 5, 5), 2000L);
		List<OfferRecord> original = store.export();

		service.persistOfferState();

		assertTrue("RSN-keyed offers key written",
			configStore.containsKey("persistedOffers_Zezima"));

		List<OfferRecord> loaded = service.loadPersistedOfferRecords();
		assertEquals(original.size(), loaded.size());

		Map<Long, OfferRecord> byId = new HashMap<>();
		for (OfferRecord r : loaded)
		{
			byId.put(r.getOfferId(), r);
		}
		for (OfferRecord o : original)
		{
			OfferRecord r = byId.get(o.getOfferId());
			assertTrue("offerId preserved across persist/load", r != null);
			assertEquals(o.getItemId(), r.getItemId());
			assertEquals(o.getState(), r.getState());
			assertEquals(o.getFilledQuantity(), r.getFilledQuantity());
			assertEquals(o.getCreatedAtMillis(), r.getCreatedAtMillis());
		}
	}

	@Test
	public void persist_withNullRsn_writesNoKey()
	{
		when(session.getRsn()).thenReturn(null);
		// no lastKnownRsn in config either

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();

		assertTrue("no config keys written during a null-RSN window", configStore.isEmpty());
		verify(configManager, never()).setConfiguration(eq(CONFIG_GROUP), anyString(), any());
	}

	@Test
	public void persist_withEmptyStore_preservesPreviouslyPersistedOffers()
	{
		when(session.getRsn()).thenReturn("Zezima");

		// First persist with real offers in the store.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		store.apply(sig(1, GrandExchangeOfferState.BOUGHT, 5678, 5, 5), 2000L);
		List<OfferRecord> original = store.export();
		service.persistOfferState();
		assertTrue("offers persisted on first save",
			configStore.containsKey("persistedOffers_Zezima"));

		// Now the store goes transiently empty (logout/hop window) and persist fires again.
		store.importRecords(Collections.emptyList());
		assertTrue("store is empty before second persist", store.export().isEmpty());
		service.persistOfferState();

		// The previously-persisted offers must NOT be wiped.
		assertTrue("persisted offers key still present after empty-store persist",
			configStore.containsKey("persistedOffers_Zezima"));
		verify(configManager, never())
			.unsetConfiguration(eq(CONFIG_GROUP), eq("persistedOffers_Zezima"));
		verify(configManager, never())
			.unsetConfiguration(eq(CONFIG_GROUP), eq("persistedOffers_lastSession"));

		List<OfferRecord> loaded = service.loadPersistedOfferRecords();
		assertEquals("previously-persisted offers survive the empty-store persist",
			original.size(), loaded.size());
	}

	@Test
	public void persist_fallsBackToLastKnownRsn_whenSessionRsnMissing()
	{
		when(session.getRsn()).thenReturn(null);
		rsProfileStore.put("lastKnownRsn", "Durial321");

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();

		assertTrue("persisted under the fallback RSN key",
			configStore.containsKey("persistedOffers_Durial321"));
		assertFalse("no unknown-RSN key written",
			configStore.containsKey("persistedOffers_unknown"));
	}

	@Test
	public void load_doesNotBorrowAnotherAccountsOffers()
	{
		when(session.getRsn()).thenReturn("Durial321");
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();
		configStore.put("persistedOffers_lastSession", configStore.get("persistedOffers_Durial321"));

		when(session.getRsn()).thenReturn("Zezima");

		assertTrue("an account with no saved offers must not load another account's",
			service.loadPersistedOfferRecords().isEmpty());
	}

	@Test
	public void persist_ignoresProfileWideLastKnownRsnFromAnotherClient()
	{
		when(session.getRsn()).thenReturn(null);
		configStore.put("lastKnownRsn", "Durial321");

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();

		assertFalse("offers must not be saved under another client's RSN",
			configStore.containsKey("persistedOffers_Durial321"));
	}

	@Test
	public void persist_usesTheStoresOwnerOnceSessionRsnClears()
	{
		when(session.getRsn()).thenReturn("Zezima");
		service.preloadPersistedOffers();
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);

		when(session.getRsn()).thenReturn(null);
		rsProfileStore.put("lastKnownRsn", "Durial321");
		service.persistOfferState();

		assertTrue("saved under the account the offers belong to",
			configStore.containsKey("persistedOffers_Zezima"));
		assertFalse(configStore.containsKey("persistedOffers_Durial321"));
	}

	@Test
	public void persist_writesNoProfileWideSharedKey()
	{
		when(session.getRsn()).thenReturn("Zezima");
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();

		assertFalse(configStore.containsKey("persistedOffers_lastSession"));
	}

	@Test
	public void rsnResolvingAfterPreload_restoresThatAccountsLedger()
	{
		com.flipsmart.trading.RoundTripLedger saved = new com.flipsmart.trading.RoundTripLedger();
		saved.recordFill("Zezima", 555, true, 40);
		configStore.put("roundTripLedger_Zezima", new Gson().toJson(saved.export("Zezima")));

		when(session.getRsn()).thenReturn(null);
		service.preloadPersistedOffers();
		assertEquals("nothing to restore before the RSN is known", 0, ledger.heldQuantity("Zezima", 555));

		when(session.getRsn()).thenReturn("Zezima");
		service.onRsnResolved();

		assertEquals(40, ledger.heldQuantity("Zezima", 555));
	}

	@Test
	public void releaseForLogout_savesThenEmptiesTheStore()
	{
		when(session.getRsn()).thenReturn("Zezima");
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);

		service.releaseForLogout();

		assertTrue("the next account must start from an empty store", store.export().isEmpty());
		assertEquals("the outgoing account's offers are saved first", 1,
			service.loadPersistedOfferRecords().size());
	}

	/**
	 * A partial-cancel buy (total=5, filled=2, CANCELLED_PARTIAL) that is gone from live slots
	 * on login must produce exactly one offline fill registered at the reconciled filled qty (2),
	 * never the order total (5) and never a double-count (5+2=7).
	 */
	@Test
	public void offlinePartialCancelRegistersSingleBackfillAtReconciledQty()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		// We've synced before (marker 500) and this fill is fresh since then (activity 2000).
		configStore.put(SYNC_MARKER_ZEZIMA, PRIOR_SYNC_AT);
		// Item still in inventory (2 traded units), so the inventory gate allows the re-add.
		when(activeFlipTracker.getInventoryCountForItem(111)).thenReturn(2);

		// Build a CANCELLED_PARTIAL record: place a buy, then cancel with 2 fills of 5.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 111, 0, 5), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.CANCELLED_BUY, 111, 2, 5), 2000L);

		// Confirm the store has the partial-cancel record before persisting.
		List<OfferRecord> records = store.export();
		assertEquals(1, records.size());
		assertEquals(OfferState.CANCELLED_PARTIAL, records.get(0).getState());
		assertEquals(2, records.get(0).getFilledQuantity());

		// Persist this session state so syncOfflineFills can load it.
		service.persistOfferState();
		store.importRecords(Collections.emptyList()); // simulate fresh login — store is empty

		// Live GE slots are empty on login (the partial-cancel slot is gone).
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		// The reconciler plan routes the gone record to offlineCollected.
		// Exactly one registerOfflineFill must fire — never twice (no double-count).
		verify(geHistoryService, times(1)).registerOfflineFill(111);

		// Collected qty must be the reconciled filled qty (2), never the order total (5).
		verify(session, times(1)).addCollectedItem(111, 2);
		verify(session, never()).addCollectedItem(eq(111), eq(5));
	}

	/**
	 * An offline-collected BUY (filled>0) whose item is no longer in inventory (sold/used offline)
	 * must NOT be re-added to the collected set — only the History backfill fires. Re-adding it
	 * strands a phantom collect/sell prompt every login (#736 regression).
	 */
	@Test
	public void offlineCollectedBuyWithNoInventory_doesNotReAddCollectedItem()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		configStore.put(SYNC_MARKER_ZEZIMA, PRIOR_SYNC_AT); // fresh since last sync (activity 2000)
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(0);

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 4824, 0, 10), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);

		service.persistOfferState();
		store.importRecords(Collections.emptyList());
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		verify(session, never()).addCollectedItem(eq(4824), anyInt());
		verify(geHistoryService, times(1)).registerOfflineFill(4824);
	}

	/**
	 * An offline-collected BUY whose item IS still in inventory is added to the collected set
	 * at min(inventory, filled), and a History backfill fires.
	 */
	@Test
	public void offlineCollectedBuyWithInventory_addsCollectedItemAtMinQty()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		configStore.put(SYNC_MARKER_ZEZIMA, PRIOR_SYNC_AT); // fresh since last sync (activity 2000)
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(7);

		store.apply(sig(0, GrandExchangeOfferState.BUYING, 4824, 0, 10), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4824, 10, 10), 2000L);

		service.persistOfferState();
		store.importRecords(Collections.emptyList());
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		verify(session, times(1)).addCollectedItem(4824, 7);
		verify(geHistoryService, times(1)).registerOfflineFill(4824);
	}

	/**
	 * After reconcilePersistedIntoStore (via preloadPersistedOffers), an offline-collected record
	 * imported into the store must be TERMINAL — not returned by liveOffers() and not reported as a
	 * live buy — so the auto-mode stale queue can't re-flag it and pruning can remove it (#736).
	 */
	@Test
	public void offlineCollectedImportIsTerminal_notLive()
	{
		when(session.getRsn()).thenReturn("Zezima");

		// A partial-cancel buy (CANCELLED_PARTIAL — non-terminal) that is gone from live slots.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 4824, 0, 5), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.CANCELLED_BUY, 4824, 2, 5), 2000L);
		assertEquals(OfferState.CANCELLED_PARTIAL, store.export().get(0).getState());

		service.persistOfferState();
		store.importRecords(Collections.emptyList());
		// Live slots ARE readable (a different offer occupies slot 1), so reconcile can correctly
		// classify the gone 4824 record as offline-collected and terminalize it.
		ItemComposition comp999 = itemComp("i999");
		when(itemManager.getItemComposition(999)).thenReturn(comp999);
		GrandExchangeOffer live999 = geOffer(999, GrandExchangeOfferState.BUYING, 5, 100);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, live999});

		service.preloadPersistedOffers();

		assertTrue("offline-collected import must not be a live offer", store.liveOffers().isEmpty());
		assertFalse("offline-collected import must not report as a live buy",
			store.hasLiveBuyOfferForItem(4824));
		OfferRecord imported = store.forItem(4824).get(0);
		assertTrue("imported offline-collected record must be terminal", imported.getState().isTerminal());
	}

	/**
	 * End-to-end: a restored collected item whose store record is terminal and whose inventory is 0
	 * is pruned (its phantom prompt removed). isItemKnownPresent must return false for it.
	 */
	@Test
	public void restoredPhantomCollectedItem_isPruned()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.getCollectedItemIds()).thenReturn(new java.util.HashSet<>(java.util.Arrays.asList(4824)));
		when(activeFlipTracker.getInventoryCountForItem(4824)).thenReturn(0);

		// Terminal store record for the item (as Part B would import it), no live offer.
		OfferRecord terminal = OfferRecord.newOffer(1L, 0, 4824, "Rune nails", true, 5, 100, 1000L)
			.withFill(2, 200L, OfferState.CANCELLED_PARTIAL, 2000L)
			.withState(OfferState.COLLECTED, 3000L);
		store.importRecords(java.util.Collections.singletonList(terminal));

		int removed = service.pruneStaleCollectedItems();

		assertEquals("phantom collected item with terminal record + no inventory must be pruned", 1, removed);
		verify(session, times(1)).removeCollectedItem(4824);
	}

	/**
	 * A non-terminal persisted record last active BEFORE the previous sync is a leftover from an
	 * earlier session (already backfilled) — relogging must not re-fire the "open GE History" prompt
	 * for it. This is the false-nag the user hit: a relog with no new trades still prompted.
	 */
	@Test
	public void unresolvedOfflineRecordIsOfferedOnceThenNeverAgain()
	{
		// #1197: the freshness cutoff suppressed every genuine offline fill. A record's
		// last-activity is when the plugin last OBSERVED a change, and an offline fill is by
		// definition a change it did not observe, so the timestamp always trailed a marker that
		// advanced on every sync. Offering now terminalises the record, and the reconciler skips
		// terminal records — that, not a clock comparison, is what bounds it to exactly once.
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 222, 0, 5), 1000L);
		store.apply(sig(0, GrandExchangeOfferState.CANCELLED_BUY, 222, 2, 5), 2000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();
		verify(geHistoryService, times(1)).registerOfflineFill(222);

		// A second login over the now-terminal record must not offer it again.
		service.syncOfflineFills();
		verify(geHistoryService, times(1)).registerOfflineFill(222);
	}

	@Test
	public void unloadedGeSnapshotAtSyncDefersInsteadOfOffering()
	{
		// A null offer array means GE data has not synced; reconciling against it would read every
		// live offer as gone. Distinct from an array of EMPTY slots, which genuinely means no live
		// offers and MUST still be offered — that is the case #1197 exists for.
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		store.apply(sig(0, GrandExchangeOfferState.SELLING, 444, 0, 10), 1000L);
		service.persistOfferState();
		// GE data has not synced yet: the client returns no offer array at all.
		when(client.getGrandExchangeOffers()).thenReturn(null);

		long start = fakeNow;
		service.syncOfflineFills();

		verify(geHistoryService, never()).registerOfflineFill(444);
		assertTrue("must wait the full budget before giving up",
			fakeNow - start >= OfflineSyncService.GE_SNAPSHOT_WAIT_MS);
	}

	/**
	 * A sync scheduled by an earlier login can still be waiting when a later one reconciles.
	 * Completion is what retires it — without that check the stale waiter reconciles a second
	 * time and re-offers records the winner already terminalised.
	 */
	@Test
	public void aWaiterRetiresOnceAnotherSyncHasCompleted()
	{
		stageCompletedOfflineSell(444);
		when(client.getGrandExchangeOffers()).thenReturn(null);

		// The wait starts while the snapshot is unreadable...
		service.syncOfflineFills();
		verify(geHistoryService, never()).registerOfflineFill(444);

		// ...and another login reconciles in the meantime.
		when(session.isOfflineSyncCompleted()).thenReturn(true);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		service.syncOfflineFills();

		verify(geHistoryService, never()).registerOfflineFill(444);
	}

	/**
	 * The blob is re-read when the snapshot lands, not when the sync is scheduled. The wait can
	 * span half a minute and a world hop, and reconciling the older copy resurrects records the
	 * newer one has already retired.
	 */
	@Test
	public void persistedRecordsAreLoadedAfterTheSnapshotArrives()
	{
		stageCompletedOfflineSell(444);
		java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
		when(client.getGrandExchangeOffers())
			.thenAnswer(inv -> polls.getAndIncrement() < 5 ? null : new GrandExchangeOffer[0]);

		// Written after the sync is scheduled: only a load that happens post-wait can see it.
		service.syncOfflineFills();

		assertEquals(5, pollsElapsed);
		verify(geHistoryService, times(1)).registerOfflineFill(444);
	}

	/**
	 * The wait is a deadline, not a retry count. ClientThread re-runs a deferred task on every
	 * invoke() rather than once per game tick, so a count-based budget expires in a couple of
	 * seconds of wall clock — found in live QA, where 15 retries elapsed inside one second. A
	 * snapshot that takes many retries but little time must still be waited for.
	 */
	@Test
	public void manyCheapRetriesDoNotExhaustTheWait()
	{
		stageCompletedOfflineSell(444);

		// 500 retries — far past any sane retry cap, but only 10s of clock at 20ms apiece.
		java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
		when(client.getGrandExchangeOffers())
			.thenAnswer(inv -> polls.getAndIncrement() < 500 ? null : new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertEquals(500, pollsElapsed);
		verify(geHistoryService, times(1)).registerOfflineFill(444);
	}

	/**
	 * The completion flag is the contract "the offer state you are looking at has been
	 * reconciled". Setting it at schedule time made that false for the whole wait, and
	 * permanently false-positive for a session whose snapshot never loaded — the sync was
	 * marked done having classified nothing, with nothing left to retry it (#1203).
	 */
	@Test
	public void syncThatNeverSeesAGeSnapshotIsNotMarkedComplete()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		when(client.getGrandExchangeOffers()).thenReturn(null);

		service.syncOfflineFills();

		verify(session, never()).setOfflineSyncCompleted(true);
	}

	/**
	 * The real failure #1203 describes: a slow login where the snapshot lands after the sync
	 * fires. The offline fill must still be classified once GE data arrives, not skipped for
	 * the session.
	 */
	@Test
	public void geSnapshotArrivingLateIsReconciledOnceItLoads()
	{
		stageCompletedOfflineSell(444);

		// Null for the first three polls, then the client finishes syncing GE data.
		java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
		when(client.getGrandExchangeOffers())
			.thenAnswer(inv -> polls.getAndIncrement() < 3 ? null : new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertEquals(3, pollsElapsed);
		verify(geHistoryService, times(1)).registerOfflineFill(444);
		verify(session, times(1)).setOfflineSyncCompleted(true);
	}



	@Test
	public void noOfflineSyncMarkerIsWritten()
	{
		// The offlineSyncAt_<rsn> key is gone: it could not distinguish "already offered" from
		// "never observed", and advancing it on every sync is what broke the prompt.
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertFalse(configStore.containsKey(SYNC_MARKER_ZEZIMA));
	}

	/**
	 * Blob-growth guard (#759 release): at preload the GE slots are usually not loaded yet, so the
	 * live snapshot is empty. Reconciling a still-live persisted offer against that empty snapshot
	 * must NOT manufacture a terminal COLLECTED duplicate — doing so grew the persisted blob ~8
	 * records every login. When slots are unreadable, classification is deferred to the +2s sync.
	 */
	@Test
	public void preloadWithUnloadedSlots_doesNotManufactureTerminalDuplicate()
	{
		when(session.getRsn()).thenReturn("Zezima");

		// A still-live BUY offer persisted from last session (NEW, slot 0).
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 7777, 0, 10), 1000L);
		service.persistOfferState();
		store.importRecords(Collections.emptyList());

		// GE slots not loaded yet at preload time (the login-timing race) → empty snapshot.
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.preloadPersistedOffers();

		// The record must be CARRIED, not dropped. This assertion used to require the store to be
		// empty for the item, which conflated "do not manufacture a terminal duplicate" with
		// "discard the record" — and the discard erased a still-held position's cost basis on the
		// persist that follows. Classification is deferred to the +2s sync, which cannot classify a
		// record that is no longer there.
		List<OfferRecord> carried = store.forItem(7777);
		assertEquals("record carried across an unreadable-slot preload", 1, carried.size());
		assertFalse("no COLLECTED duplicate manufactured when GE slots are unloaded",
			carried.get(0).getState().isTerminal());
	}

	@Test
	public void preload_withUnreadableGeSnapshot_preservesLiveOffers()
	{
		when(session.getRsn()).thenReturn("Zezima");
		// A live buy sits in slot 0 and is persisted.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();
		org.junit.Assert.assertNotNull("sanity: live offer present before preload", store.bySlot(0));

		// Simulate a world hop: the GE offers array is not loaded yet.
		when(client.getGrandExchangeOffers()).thenReturn(null);
		service.preloadPersistedOffers();

		org.junit.Assert.assertNotNull("live offer must survive an unreadable-snapshot preload", store.bySlot(0));
		assertEquals(1234, store.bySlot(0).getItemId());
	}

	@Test
	public void preload_withNonNullButEmptyGeSnapshot_preservesLiveOffers()
	{
		when(session.getRsn()).thenReturn("Zezima");
		// A live buy sits in slot 0 and is persisted.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), 1000L);
		service.persistOfferState();
		org.junit.Assert.assertNotNull("sanity: live offer present before preload", store.bySlot(0));

		// World hop: the GE offers array is present but not yet populated — every slot reads EMPTY.
		GrandExchangeOffer empty = mock(GrandExchangeOffer.class);
		when(empty.getState()).thenReturn(GrandExchangeOfferState.EMPTY);
		when(client.getGrandExchangeOffers())
			.thenReturn(new GrandExchangeOffer[] { empty, empty, empty, empty, empty, empty, empty, empty });
		service.preloadPersistedOffers();

		org.junit.Assert.assertNotNull("live offer must survive a non-null-but-empty snapshot preload",
			store.bySlot(0));
		assertEquals(1234, store.bySlot(0).getItemId());
	}

	/**
	 * A collected buy is the cost basis for the sell that follows it, so breakeven and profit go
	 * unresolvable if a reconcile drops it. LOGGED_IN fires on every world hop, so this ran
	 * mid-session with no logout, and the following persist wrote the loss through to disk.
	 */
	@Test
	public void preload_withReadableGeSnapshot_preservesCollectedBuyHistory()
	{
		when(session.getRsn()).thenReturn("Zezima");

		// Wall-clock relative: the service reconciles against System.currentTimeMillis().
		long now = System.currentTimeMillis();

		// Earlier this session: bought 10 of item 4444 and collected them (terminal history).
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 4444, 0, 10), now - 300_000L);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 4444, 10, 10), now - 200_000L);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 4444, 10, 10), now - 100_000L);
		// A live sell for a different item occupies slot 1.
		store.apply(sig(1, GrandExchangeOfferState.SELLING, 5555, 0, 10), now - 50_000L);
		service.persistOfferState();

		assertFalse("sanity: collected buy present before preload", store.forItem(4444).isEmpty());

		// World hop where the GE snapshot IS readable: slot 1 still holds the live sell.
		ItemComposition comp5555 = itemComp("i5555");
		when(itemManager.getItemComposition(5555)).thenReturn(comp5555);
		GrandExchangeOffer liveSell = geOffer(5555, GrandExchangeOfferState.SELLING, 10, 100);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, liveSell});

		service.preloadPersistedOffers();

		boolean survivedInStore = !store.forItem(4444).isEmpty();

		// The next persist writes the store back over the saved blob, so if the record was
		// dropped in memory it is also gone from disk — a relog cannot bring it back.
		store.apply(sig(2, GrandExchangeOfferState.BUYING, 6666, 0, 5), 5000L);
		service.persistOfferState();
		boolean survivedInPersistence = configStore.get("persistedOffers_Zezima") != null
			&& configStore.get("persistedOffers_Zezima").contains("4444");

		assertTrue("collected buy history must survive a readable-snapshot preload", survivedInStore);
		assertTrue("collected buy history must survive the following persist", survivedInPersistence);
	}

	@Test
	public void terminalHistoryRetention_dropsRecordsOlderThanTheWindow()
	{
		long now = 10_000_000_000L;
		// A collect only terminalizes a filled offer, so each record runs BUYING -> BOUGHT -> EMPTY.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 111, 0, 10), now);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 111, 10, 10), now);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 111, 10, 10),
			now - OfflineSyncService.TERMINAL_HISTORY_RETENTION_MS - 1);
		store.apply(sig(1, GrandExchangeOfferState.BUYING, 222, 0, 10), now);
		store.apply(sig(1, GrandExchangeOfferState.BOUGHT, 222, 10, 10), now);
		store.apply(sig(1, GrandExchangeOfferState.EMPTY, 222, 10, 10), now - 1000L);

		List<OfferRecord> retained =
			service.retainRecentTerminalHistory(store.export(), now);

		assertEquals("only the in-window terminal record is retained", 1, retained.size());
		assertEquals(222, retained.get(0).getItemId());
	}

	/**
	 * Age is the wrong sole criterion. A buy collected two days ago is still the cost basis for
	 * stock the player is holding right now, and dropping it puts breakeven back to "?" — the same
	 * defect the retention was added to fix, just on a slower clock.
	 */
	@Test
	public void terminalHistoryRetention_keepsRecordsBackingAnOpenPosition()
	{
		when(session.getRsn()).thenReturn("Zezima");
		long now = System.currentTimeMillis();
		long longAgo = now - OfflineSyncService.TERMINAL_HISTORY_RETENTION_MS - 60_000L;

		// Bought and collected well outside the window, but never sold: the position is still open.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 333, 0, 10), longAgo);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 333, 10, 10), longAgo);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 333, 10, 10), longAgo);
		ledger.recordFill("Zezima", 333, true, 10);

		// Equally old, but fully liquidated — nothing depends on it any more.
		store.apply(sig(1, GrandExchangeOfferState.BUYING, 444, 0, 10), longAgo);
		store.apply(sig(1, GrandExchangeOfferState.BOUGHT, 444, 10, 10), longAgo);
		store.apply(sig(1, GrandExchangeOfferState.EMPTY, 444, 10, 10), longAgo);
		ledger.recordFill("Zezima", 444, true, 10);
		ledger.recordFill("Zezima", 444, false, 10);

		List<OfferRecord> retained = service.retainRecentTerminalHistory(store.export(), now);

		java.util.Set<Integer> items = new java.util.HashSet<>();
		for (OfferRecord r : retained)
		{
			items.add(r.getItemId());
		}
		assertTrue("a held position keeps its basis however old", items.contains(333));
		assertFalse("a liquidated position ages out as before", items.contains(444));
	}

	/**
	 * The exemption is only as good as the ledger backing it. On a cold start the ledger lives in
	 * config, not memory, so it has to be restored before retention asks it what is still held —
	 * otherwise every held position reads as zero and its basis ages out exactly as before.
	 */
	@Test
	public void terminalHistoryRetention_consultsAPersistedLedgerOnAColdStart()
	{
		when(session.getRsn()).thenReturn("Zezima");
		long longAgo = System.currentTimeMillis()
			- OfflineSyncService.TERMINAL_HISTORY_RETENTION_MS - 60_000L;

		// An old, collected buy for an item the player still holds.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 333, 0, 10), longAgo);
		store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 333, 10, 10), longAgo);
		store.apply(sig(0, GrandExchangeOfferState.EMPTY, 333, 10, 10), longAgo);
		service.persistOfferState();

		// A cold start: the ledger is empty in memory and its state sits in config.
		configStore.put("roundTripLedger_Zezima", "{\"333\":{\"heldQuantity\":10,\"cycleId\":1}}");
		store.importRecords(Collections.emptyList());
		when(client.getGrandExchangeOffers()).thenReturn(null);

		service.preloadPersistedOffers();

		assertFalse("the held position's basis must survive a cold start",
			store.forItem(333).isEmpty());
	}

	@Test
	public void terminalHistoryRetention_capsRecordCountKeepingNewest()
	{
		long now = 10_000_000_000L;
		for (int i = 0; i < OfflineSyncService.MAX_RETAINED_TERMINAL_RECORDS + 25; i++)
		{
			int itemId = 1000 + i;
			store.apply(sig(0, GrandExchangeOfferState.BUYING, itemId, 0, 1), now);
			store.apply(sig(0, GrandExchangeOfferState.BOUGHT, itemId, 1, 1), now);
			// Newer index == more recent activity.
			store.apply(sig(0, GrandExchangeOfferState.EMPTY, itemId, 1, 1), now - 100_000L + i);
		}

		List<OfferRecord> retained =
			service.retainRecentTerminalHistory(store.export(), now);

		assertEquals("retained set is capped", OfflineSyncService.MAX_RETAINED_TERMINAL_RECORDS,
			retained.size());
		assertEquals("newest record is kept", 1000 + OfflineSyncService.MAX_RETAINED_TERMINAL_RECORDS + 24,
			retained.get(0).getItemId());
	}

	@Test
	public void relog_restoresOfferAge_forStillLiveOffer()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);

		// Offer placed long ago — activity anchored at 1000.
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 111, 0, 5), 1000L);
		service.persistOfferState();

		// Fresh login re-anchors the still-live offer to "now" (9000).
		store.importRecords(Collections.emptyList());
		store.apply(sig(0, GrandExchangeOfferState.BUYING, 111, 0, 5), 9000L);
		assertEquals("re-anchored to login time before restore", 9000L,
			store.bySlot(0).getEffectiveLastActivityAtMillis());

		ItemComposition comp = itemComp("i111");
		when(itemManager.getItemComposition(111)).thenReturn(comp);
		GrandExchangeOffer live = geOffer(111, GrandExchangeOfferState.BUYING, 5, 100);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{live});

		service.syncOfflineFills();

		assertEquals("offer age restored across relog", 1000L,
			store.bySlot(0).getEffectiveLastActivityAtMillis());
	}

	/**
	 * A sell that completes while offline must decrement the round-trip ledger's held quantity the
	 * same way a live sell fill would, so a full liquidation closes the cycle. Without this the held
	 * count never returns to zero, the cycle never closes, and its cost basis blends buys the player
	 * has already sold — the overstated GE breakeven a user reported.
	 */
	@Test
	public void offlineCollectedSellClosesTheRoundTripCycle()
	{
		// A buy of 10 counted live: held = 10, cycle 1 open.
		ledger.recordFill("Zezima", 555, true, 10);
		assertEquals(10, ledger.heldQuantity("Zezima", 555));
		int cycleBefore = ledger.peekRoundTripId("Zezima", 555);

		// A sell of all 10 that completed while offline.
		stageCompletedOfflineSell(555);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();

		assertEquals("offline sell must decrement held to zero", 0, ledger.heldQuantity("Zezima", 555));
		assertEquals("a full liquidation must close the cycle", cycleBefore + 1,
			(int) ledger.peekRoundTripId("Zezima", 555));
	}

	/**
	 * The decrement is applied exactly once. Terminalising the offered record is the guard — a second
	 * login over the now-terminal sell must not re-decrement held or run the cycle away.
	 */
	@Test
	public void offlineCollectedSellDecrementsHeldExactlyOnce()
	{
		ledger.recordFill("Zezima", 555, true, 10);
		stageCompletedOfflineSell(555);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);

		service.syncOfflineFills();
		int cycleAfterFirst = ledger.peekRoundTripId("Zezima", 555);

		service.syncOfflineFills();

		assertEquals("held stays zero across a second sync", 0, ledger.heldQuantity("Zezima", 555));
		assertEquals("the cycle must not advance a second time", cycleAfterFirst,
			(int) ledger.peekRoundTripId("Zezima", 555));
	}

	/**
	 * Mirrors the live QA path exactly: the held position and the offline sell both arrive as
	 * PERSISTED blobs (ledger restored from config, sell restored from the persisted offers), rather
	 * than being built in-memory. Proves the decrement fires against an imported ledger entry.
	 */
	@Test
	public void offlineCollectedSell_fromPersistedBlobs_closesCycle()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);

		// Held 3 of item 555, cycle 1 — as if restored from a previous session's ledger.
		configStore.put("roundTripLedger_Zezima",
			"{\"555\":{\"heldQuantity\":3,\"cycleId\":1,\"boughtQuantity\":3,\"boughtSpent\":2991,\"absorbedBySlotDir\":{}}}");

		// A FILLED (non-terminal) sell of all 3 that completed offline, persisted into the offers blob.
		OfferRecord sell = OfferRecord.newOffer(999300888L, 0, 555, "i555", false, 3, 1000, 1000L)
			.withFill(3, 2000L, OfferState.FILLED, 2000L);
		configStore.put("persistedOffers_Zezima", new Gson().toJson(java.util.Collections.singletonList(sell)));

		// Import the ledger from config (preload), exactly as login does.
		when(client.getGrandExchangeOffers()).thenReturn(null);
		service.preloadPersistedOffers();
		assertEquals("sanity: ledger imported held=3", 3, ledger.heldQuantity("Zezima", 555));

		// Now the offline sync classifies the sell and (with the fix) decrements.
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		service.syncOfflineFills();

		assertEquals("offline sell must decrement the imported held to zero", 0,
			ledger.heldQuantity("Zezima", 555));
		assertEquals("full liquidation must close the imported cycle", 2,
			(int) ledger.peekRoundTripId("Zezima", 555));
	}

	/** A sell cancelled while offline ends unseen, so its slot baseline must not outlive it. */
	@Test
	public void offlineSyncForgetsBaselinesOfOffersNoLongerInASlot()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		// Slot 1 sell (key 2) died offline at 40; slot 2 sell (key 4) is still live at 10.
		configStore.put("roundTripLedger_Zezima",
			"{\"555\":{\"heldQuantity\":70,\"cycleId\":1,\"absorbedBySlotDir\":{\"2\":40,\"4\":10}}}");
		OfferRecord live = OfferRecord.newOffer(7L, 2, 555, "i555", false, 20, 100, 1000L)
			.withFill(10, 1000L, OfferState.PARTIAL_FILL, 2000L);
		configStore.put("persistedOffers_Zezima", new Gson().toJson(Collections.singletonList(live)));
		GrandExchangeOffer liveOffer = geOffer(555, GrandExchangeOfferState.SELLING, 20, 100);
		when(itemManager.getItemComposition(anyInt())).thenAnswer(inv -> itemComp("i555"));
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, null, liveOffer});

		service.preloadPersistedOffers();
		service.syncOfflineFills();

		// Live slot keeps its baseline (10 -> 20 is 10 more); the dead slot restarts at zero.
		ledger.recordFillGuarded("Zezima", 555, 2, false, 10, 20, true);
		assertEquals(60, ledger.heldQuantity("Zezima", 555));
		ledger.recordFillGuarded("Zezima", 555, 1, false, 60, 60, true);
		assertEquals(0, ledger.heldQuantity("Zezima", 555));
		assertEquals(2, (int) ledger.peekRoundTripId("Zezima", 555));
	}

	/** Log in with a sell of 100 that was seen filling to {@code filled}, its slot since emptied elsewhere. */
	private int heldAfterSellVanishes(int filled, OfferState state)
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		ledger.recordFillGuarded("Zezima", 555, 0, true, 150, 150, true);
		ledger.recordFillGuarded("Zezima", 555, 1, false, filled, filled, state != OfferState.PARTIAL_FILL);
		configStore.put("roundTripLedger_Zezima", new Gson().toJson(ledger.export("Zezima")));
		ledger.clear();
		OfferRecord sell = OfferRecord.newOffer(7L, 1, 555, "i555", false, 100, 100, 1000L)
			.withFill(filled, filled * 100L, state, 2000L);
		configStore.put("persistedOffers_Zezima", new Gson().toJson(Collections.singletonList(sell)));
		when(client.getGrandExchangeOffers()).thenReturn(null);
		service.preloadPersistedOffers();
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		service.syncOfflineFills();
		return ledger.heldQuantity("Zezima", 555);
	}

	@Test
	public void partSoldLiveThenCollectedOffline_isNotSubtractedTwice()
	{
		assertEquals(110, heldAfterSellVanishes(40, OfferState.PARTIAL_FILL));
	}

	@Test
	public void fullySoldLiveThenCollectedOffline_isNotSubtractedTwice()
	{
		assertEquals(50, heldAfterSellVanishes(100, OfferState.FILLED));
	}

	private static GrandExchangeOffer geOffer(int itemId, GrandExchangeOfferState state, int total, int price)
	{
		GrandExchangeOffer o = mock(GrandExchangeOffer.class);
		when(o.getItemId()).thenReturn(itemId);
		when(o.getState()).thenReturn(state);
		when(o.getTotalQuantity()).thenReturn(total);
		when(o.getPrice()).thenAnswer(GpAnswer.gp(price));
		when(o.getQuantitySold()).thenReturn(0);
		when(o.getSpent()).thenAnswer(GpAnswer.gp(0));
		return o;
	}

	private static ItemComposition itemComp(String name)
	{
		ItemComposition c = mock(ItemComposition.class);
		when(c.getName()).thenReturn(name);
		return c;
	}

	private static com.flipsmart.domain.offer.OfferSignal sig(int slot, GrandExchangeOfferState s, int itemId, int sold, int total)
	{
		return new com.flipsmart.domain.offer.OfferSignal(slot, s, itemId, "i" + itemId, total, 100, sold, (long) sold * 100);
	}

	@Test
	public void heldIsCappedOnlyOnceSyncedAndOnlyWhenOwnedStockIsKnown()
	{
		when(session.getRsn()).thenReturn("Zezima");
		ledger.recordFill("Zezima", 555, true, 40);

		service.capHeldToOwned(Collections.emptyMap());
		assertEquals("offline sync still pending", 40, ledger.heldQuantity("Zezima", 555));
		when(session.isOfflineSyncCompleted()).thenReturn(true);
		service.capHeldToOwned(null);
		assertEquals("owned stock unreadable", 40, ledger.heldQuantity("Zezima", 555));
		service.capHeldToOwned(Collections.emptyMap());
		assertEquals(0, ledger.heldQuantity("Zezima", 555));
	}

	private static com.flipsmart.domain.offer.OfferSignal at(int slot, GrandExchangeOfferState state, int sold, int total)
	{
		return sig(slot, state, 555, sold, total);
	}

	/** Real store and logger feeding the ledger, as in the client. */
	private void tradeLive(com.flipsmart.domain.offer.OfferSignal... signals)
	{
		for (com.flipsmart.domain.offer.OfferSignal signal : signals)
		{
			store.apply(signal, 1000L);
		}
	}

	private void wireLiveLogger()
	{
		when(session.getRsn()).thenReturn("Zezima");
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		FlipSmartApiClient api = mock(FlipSmartApiClient.class);
		when(api.recordTransactionAsync(any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(null));
		store.addListener(new TransactionLogger(api, session, () -> java.util.Optional.of("Zezima"), ledger)::onOfferEvent);
		ItemComposition name = itemComp("i555");
		when(itemManager.getItemComposition(anyInt())).thenReturn(name);
	}

	private void restartWith(GrandExchangeOffer... slots)
	{
		service.persistOfferState();
		store.importRecords(Collections.emptyList());
		ledger.clear();
		when(client.getGrandExchangeOffers()).thenReturn(slots);
		service.preloadPersistedOffers();
	}

	private static GrandExchangeOffer filled(GrandExchangeOfferState state, int sold)
	{
		GrandExchangeOffer o = geOffer(555, state, sold, 100);
		when(o.getQuantitySold()).thenReturn(sold);
		when(o.getSpent()).thenAnswer(GpAnswer.gp(sold * 100));
		return o;
	}

	@Test
	public void sellCancelledLiveThenRelistedOffline_closesTheCycle()
	{
		wireLiveLogger();
		tradeLive(at(0, GrandExchangeOfferState.BOUGHT, 100, 100), at(1, GrandExchangeOfferState.SELLING, 40, 100),
			at(1, GrandExchangeOfferState.CANCELLED_SELL, 40, 100));
		restartWith(null, filled(GrandExchangeOfferState.SOLD, 60));
		tradeLive(at(1, GrandExchangeOfferState.SOLD, 60, 60));
		service.syncOfflineFills();
		assertEquals(0, ledger.heldQuantity("Zezima", 555));
		assertEquals(2, (int) ledger.peekRoundTripId("Zezima", 555));
	}

	@Test
	public void sellCountedLiveThenReplacedByABuyOffline_isNotSubtractedAgain()
	{
		wireLiveLogger();
		tradeLive(at(0, GrandExchangeOfferState.BOUGHT, 100, 100), at(1, GrandExchangeOfferState.SOLD, 100, 100));
		restartWith(null, filled(GrandExchangeOfferState.BOUGHT, 100));
		tradeLive(at(1, GrandExchangeOfferState.BOUGHT, 100, 100));
		service.syncOfflineFills();
		assertEquals(100, ledger.heldQuantity("Zezima", 555));
		assertEquals(2, (int) ledger.peekRoundTripId("Zezima", 555));
	}

	@Test
	public void sellCollectedBeforeTheOfflineSync_isNotSubtractedAgain()
	{
		wireLiveLogger();
		tradeLive(at(0, GrandExchangeOfferState.BOUGHT, 150, 150), at(1, GrandExchangeOfferState.SOLD, 100, 100));
		restartWith(null, filled(GrandExchangeOfferState.SOLD, 100));
		tradeLive(at(1, GrandExchangeOfferState.EMPTY, 0, 0));
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		service.syncOfflineFills();
		assertEquals(50, ledger.heldQuantity("Zezima", 555));
		assertEquals(1, (int) ledger.peekRoundTripId("Zezima", 555));
	}

	/** Log in to a same-item order that took over slot 1 while offline, its slot readable at preload or not. */
	private void replacedOffline(boolean slotsReadable, com.flipsmart.domain.offer.OfferSignal before, int filledNow)
	{
		wireLiveLogger();
		tradeLive(before);
		GrandExchangeOffer now = filled(before.isBuy() ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD, filledNow);
		restartWith(slotsReadable ? new GrandExchangeOffer[]{null, now} : new GrandExchangeOffer[0]);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, now});
		store.apply(at(1, now.getState(), filledNow, filledNow), 9000L);
		service.syncOfflineFills();
	}

	private void assertReplacementTrackedOnItsOwn()
	{
		OfferRecord live = store.bySlot(1);
		assertEquals(50, live.getTotalQuantity());
		OfferRecord old = store.forItem(555).stream()
			.filter(r -> r.getOfferId() != live.getOfferId()).findFirst().orElseThrow(AssertionError::new);
		assertEquals(OfferState.COLLECTED, old.getState());
		assertEquals("one live record per slot", 1, store.liveOffers().size());
	}

	@Test
	public void buyReplacedOfflineByABiggerOne_isHeldInFull()
	{
		for (boolean readable : new boolean[]{true, false})
		{
			setUp();
			replacedOffline(readable, at(1, GrandExchangeOfferState.BOUGHT, 30, 30), 50);
			assertReplacementTrackedOnItsOwn();
			assertEquals(80, ledger.heldQuantity("Zezima", 555));
		}
	}

	@Test
	public void partFilledBuyReplacedOffline_doesNotShortTheNewOne()
	{
		replacedOffline(false, at(1, GrandExchangeOfferState.BUYING, 10, 30), 50);
		assertReplacementTrackedOnItsOwn();
		assertEquals(60, ledger.heldQuantity("Zezima", 555));
	}

	@Test
	public void sellReplacedOffline_isSubtractedOncePerOrder()
	{
		wireLiveLogger();
		tradeLive(at(0, GrandExchangeOfferState.BOUGHT, 200, 200), at(0, GrandExchangeOfferState.EMPTY, 0, 0));
		tradeLive(at(1, GrandExchangeOfferState.SOLD, 30, 30));
		GrandExchangeOffer now = filled(GrandExchangeOfferState.SOLD, 50);
		restartWith(null, now);
		tradeLive(at(1, GrandExchangeOfferState.SOLD, 50, 50));
		service.syncOfflineFills();
		assertEquals(120, ledger.heldQuantity("Zezima", 555));
	}

	@Test
	public void replacementDoesNotInheritTheOldOrdersAge()
	{
		replacedOffline(false, at(1, GrandExchangeOfferState.BOUGHT, 30, 30), 50);
		OfferRecord live = store.bySlot(1);
		OfferRecord old = store.forItem(555).stream()
			.filter(r -> r.getOfferId() != live.getOfferId()).findFirst().orElseThrow(AssertionError::new);
		assertTrue(live.getCreatedAtMillis() > old.getCreatedAtMillis());
	}

	/** The size carried over from the live order must not make the sync end the record still in use. */
	@Test
	public void orderThatOutgrowsItsSavedSizeBeforeTheSync_staysLive()
	{
		wireLiveLogger();
		tradeLive(at(1, GrandExchangeOfferState.BUYING, 10, 30));
		restartWith();
		tradeLive(at(1, GrandExchangeOfferState.BUYING, 20, 50), at(1, GrandExchangeOfferState.BOUGHT, 50, 50));
		GrandExchangeOffer now = filled(GrandExchangeOfferState.BOUGHT, 50);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, now});
		service.syncOfflineFills();
		assertEquals(50, store.bySlot(1).getTotalQuantity());
		assertEquals(OfferState.FILLED, store.bySlot(1).getState());
		assertEquals(50, ledger.heldQuantity("Zezima", 555));
	}

	@Test
	public void replacedSell_sendsNoPhantomSaleOnTheNextLogin()
	{
		wireLiveLogger();
		tradeLive(at(1, GrandExchangeOfferState.SOLD, 30, 30), at(1, GrandExchangeOfferState.SELLING, 20, 100),
			at(1, GrandExchangeOfferState.SELLING, 25, 100), at(1, GrandExchangeOfferState.SELLING, 31, 100));
		GrandExchangeOffer now = geOffer(555, GrandExchangeOfferState.SELLING, 100, 100);
		when(now.getQuantitySold()).thenReturn(31);
		restartWith(null, now);
		service.syncOfflineFills();
		org.mockito.Mockito.verify(transactionLogger, org.mockito.Mockito.never())
			.recordOfflineSellFill(org.mockito.ArgumentMatchers.argThat(r -> r.getFilledQuantity() != 30));
	}

	@Test
	public void replacementThatCatchesUpBeforeTheSync_isNotUndone()
	{
		wireLiveLogger();
		tradeLive(at(1, GrandExchangeOfferState.BUYING, 10, 30));
		restartWith();
		store.apply(at(1, GrandExchangeOfferState.BUYING, 5, 100), 9000L);
		store.apply(at(1, GrandExchangeOfferState.BUYING, 12, 100), 9000L);
		GrandExchangeOffer now = geOffer(555, GrandExchangeOfferState.BUYING, 100, 100);
		when(now.getQuantitySold()).thenReturn(12);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, now});
		service.syncOfflineFills();
		assertEquals(1, store.liveOffers().size());
		assertEquals("keeps its own age", 9000L, store.bySlot(1).getCreatedAtMillis());
		assertEquals(22, ledger.heldQuantity("Zezima", 555));
		org.mockito.Mockito.verify(geHistoryService).registerOfflineFill(555);
	}

	/** A finished order for the same item is not the one still in the slot. */
	@Test
	public void earlierFinishedOrder_doesNotEndTheLiveOne()
	{
		wireLiveLogger();
		tradeLive(at(0, GrandExchangeOfferState.BOUGHT, 20, 20), at(0, GrandExchangeOfferState.EMPTY, 0, 0),
			at(1, GrandExchangeOfferState.BUYING, 10, 30));
		restartWith();
		tradeLive(at(1, GrandExchangeOfferState.BUYING, 10, 30));
		GrandExchangeOffer now = geOffer(555, GrandExchangeOfferState.BUYING, 30, 100);
		when(now.getQuantitySold()).thenReturn(10);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, now});
		service.syncOfflineFills();
		assertEquals(OfferState.PARTIAL_FILL, store.bySlot(1).getState());
	}

	/** Only a same-item, same-side order can have replaced it; anything else leaves the sell to be counted by slot. */
	@Test
	public void sellWhoseSlotNowHoldsAnotherTrade_isStillCounted()
	{
		for (com.flipsmart.domain.offer.OfferSignal now : new com.flipsmart.domain.offer.OfferSignal[]{
			sig(1, GrandExchangeOfferState.SELLING, 777, 0, 5), sig(1, GrandExchangeOfferState.BUYING, 555, 0, 5)})
		{
			setUp();
			when(session.getRsn()).thenReturn("Zezima");
			when(session.isOfflineSyncCompleted()).thenReturn(false);
			configStore.put("roundTripLedger_Zezima", "{\"555\":{\"heldQuantity\":40,\"cycleId\":1}}");
			OfferRecord sell = OfferRecord.newOffer(7L, 1, 555, "i555", false, 40, 100, 1000L)
				.withFill(40, 4000L, OfferState.FILLED, 2000L);
			configStore.put("persistedOffers_Zezima", new Gson().toJson(Collections.singletonList(sell)));
			GrandExchangeOffer slot = geOffer(now.itemId, now.geState, 5, 100);
			ItemComposition name = itemComp("item");
			when(itemManager.getItemComposition(anyInt())).thenReturn(name);
			when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{null, slot});
			service.preloadPersistedOffers();
			store.apply(now, 3000L);
			service.syncOfflineFills();
			assertEquals("item " + now.itemId, 0, ledger.heldQuantity("Zezima", 555));
		}
	}
}
