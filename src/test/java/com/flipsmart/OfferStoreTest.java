package com.flipsmart;

import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.trading.OfferEvent;
import com.flipsmart.trading.OfferStore;
import com.flipsmart.domain.offer.OfferTransition;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class OfferStoreTest
{
    private static final long NOW = 1_000L;

    private static OfferSignal sig(int slot, GrandExchangeOfferState s, int itemId, int sold, int total)
    {
        return new OfferSignal(slot, s, itemId, "i" + itemId, total, 100, sold, (long) sold * 100);
    }

    @Test
    public void newOffer_isStoredAndIndexedBySlotAndItem()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);

        OfferRecord bySlot = store.bySlot(0);
        assertEquals(1234, bySlot.getItemId());
        assertEquals(OfferState.NEW, bySlot.getState());
        assertEquals(1, store.forItem(1234).size());
    }

    @Test
    public void slotReuseWithDifferentItem_doesNotCollide()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 10, 10), NOW); // collected, slot freed
        store.apply(sig(0, GrandExchangeOfferState.SELLING, 5678, 0, 5), NOW); // reuse slot 0

        assertEquals(5678, store.bySlot(0).getItemId());
        assertEquals("two distinct offer lifecycles existed in slot 0",
            2, store.allRecords().size());
        assertNotEquals(store.forItem(1234).get(0).getOfferId(),
            store.forItem(5678).get(0).getOfferId());
    }

    @Test
    public void differentItemOnOccupiedSlot_mintsFreshRecordAndLeavesStaleUntouched()
    {
        // A FILLED buy is collected off-plugin (mobile, or a "Collect all" whose EMPTY we
        // never observe), so its record stays non-terminal with its slot intact. The slot is
        // then reused by a DIFFERENT item. The incoming signal must never be applied to the
        // stale record — doing so stamps the new offer's fills onto the old item (#1248).
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW); // FILLED, uncollected
        long staleOfferId = store.bySlot(0).getOfferId();

        store.apply(sig(0, GrandExchangeOfferState.BUYING, 5678, 0, 5), NOW); // slot reused, no EMPTY

        assertEquals("slot now holds the new item's record", 5678, store.bySlot(0).getItemId());
        assertNotEquals("the new offer must not inherit the stale record's id",
            staleOfferId, store.bySlot(0).getOfferId());

        OfferRecord stale = store.forItem(1234).get(0);
        assertEquals("the stale record's fills are left intact", 10, stale.getFilledQuantity());
    }

    @Test
    public void staleSlotReuse_emitsFillEventForNewItemNotStaleOne()
    {
        // The event carries what reaches the backend as a transaction. A fill on a reused slot
        // must be attributed to the new item — never to the stale record whose collect we missed.
        OfferStore store = new OfferStore();
        List<OfferEvent> fills = new ArrayList<>();
        store.addListener(e -> {
            if (e.kind == OfferTransition.Kind.FILLED_DELTA
                || e.kind == OfferTransition.Kind.COMPLETED
                || e.kind == OfferTransition.Kind.PLACED)
            {
                fills.add(e);
            }
        });

        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW); // FILLED, uncollected
        fills.clear();

        store.apply(sig(0, GrandExchangeOfferState.SELLING, 5678, 0, 5), NOW); // slot reused, new item
        store.apply(sig(0, GrandExchangeOfferState.SOLD, 5678, 5, 5), NOW);     // it fills

        assertFalse("the new item's fill was emitted", fills.isEmpty());
        for (OfferEvent e : fills)
        {
            assertEquals("no fill may be attributed to the stale item 1234",
                5678, e.record.getItemId());
        }
    }

    @Test
    public void oppositeDirectionOnOccupiedSlot_mintsFreshRecord()
    {
        // Same slot, same item, but the collected buy is relisted as a SELL and we missed the
        // EMPTY between them. Direction distinguishes the two offers; the sell must be its own
        // record, not a mutation of the buy that would corrupt the buy's cost basis.
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW); // FILLED buy, uncollected

        store.apply(sig(0, GrandExchangeOfferState.SELLING, 1234, 0, 10), NOW); // relisted as sell

        assertFalse("slot now holds a sell offer", store.bySlot(0).isBuy());
        assertEquals("buy and sell are two distinct records", 2, store.forItem(1234).size());
        OfferRecord buy = store.forItem(1234).stream()
            .filter(OfferRecord::isBuy).findFirst().orElseThrow(AssertionError::new);
        assertEquals("the collected buy keeps its fills", 10, buy.getFilledQuantity());
    }

    @Test
    public void mismatchedCancelOnOccupiedSlot_evictsStaleRecordWithoutMintingPhantom()
    {
        // A missed EMPTY leaves a stale record in the slot. The next signal observed for that
        // slot is a CANCEL for a different item, never a live directional state. The stale
        // record must still be evicted rather than have the mismatched cancel's data stamped
        // onto it, and no phantom record should be minted purely from observing a cancellation.
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW); // FILLED, uncollected

        store.apply(sig(0, GrandExchangeOfferState.CANCELLED_SELL, 5678, 3, 5), NOW); // mismatched cancel

        assertNull("no phantom offer minted from a bare cancellation", store.bySlot(0));
        OfferRecord stale = store.forItem(1234).get(0);
        assertEquals("the stale record's state is untouched by the mismatched cancel",
            OfferState.FILLED, stale.getState());
        assertEquals("the stale record's fills are left intact", 10, stale.getFilledQuantity());
        assertTrue("item 5678 must not gain a record from a bare cancel signal",
            store.forItem(5678).isEmpty());
    }

    @Test
    public void sameItemInTwoSlots_keepsTwoDistinctOffers()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(3, GrandExchangeOfferState.SELLING, 1234, 0, 10), NOW);

        assertEquals(2, store.forItem(1234).size());
    }

    @Test
    public void collected_clearsSlotIndexButRecordRemains()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW);
        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 10, 10), NOW);

        assertNull("slot freed", store.bySlot(0));
        assertEquals(OfferState.COLLECTED, store.forItem(1234).get(0).getState());
    }

    @Test
    public void snapshotIsolation_heldListDoesNotMutate()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        List<OfferRecord> held = store.allRecords();
        int before = held.size();

        store.apply(sig(1, GrandExchangeOfferState.BUYING, 9999, 0, 10), NOW);

        assertEquals("previously-returned snapshot is immutable", before, held.size());
        assertTrue(store.allRecords().size() > before);
    }

    @Test
    public void hasActiveSellOfferForItem_trueForLiveSell_falseAfterCollect()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.SELLING, 1234, 0, 10), NOW);
        assertTrue(store.hasActiveSellOfferForItem(1234));

        store.apply(sig(0, GrandExchangeOfferState.SOLD, 1234, 10, 10), NOW);
        assertTrue("FILLED sell still occupies the slot", store.hasActiveSellOfferForItem(1234));

        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 10, 10), NOW); // collected
        assertFalse("collected sell is terminal", store.hasActiveSellOfferForItem(1234));
    }

    @Test
    public void hasActiveSellOfferForItem_ignoresBuyOffers()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        assertFalse(store.hasActiveSellOfferForItem(1234));
    }

    @Test
    public void hasActiveSellOfferForItem_terminalRecordDoesNotMaskLiveSell()
    {
        OfferStore store = new OfferStore();
        // slot 0: complete the buy lifecycle so a terminal COLLECTED record exists for item 1234
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 5), NOW);
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 5, 5), NOW);
        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 5, 5), NOW); // COLLECTED (terminal)
        // slot 1: open a live sell for the same item
        store.apply(sig(1, GrandExchangeOfferState.SELLING, 1234, 0, 5), NOW); // NEW sell
        assertTrue("live sell must be visible even when a terminal record for the same item exists",
            store.hasActiveSellOfferForItem(1234));
    }

    @Test
    public void hasLiveBuyOfferForItem_coversInFlightAndUncollected()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        assertTrue("in-flight buy", store.hasLiveBuyOfferForItem(1234));

        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW);
        assertTrue("filled but uncollected buy", store.hasLiveBuyOfferForItem(1234));

        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 10, 10), NOW); // collected
        assertFalse("collected buy is terminal", store.hasLiveBuyOfferForItem(1234));
    }

    @Test
    public void hasLiveBuyOfferForItem_ignoresSellOffers()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.SELLING, 1234, 0, 10), NOW);
        assertFalse(store.hasLiveBuyOfferForItem(1234));
    }

    @Test
    public void completedAwaitingCollection_listsFilledOnly()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW); // NEW
        store.apply(sig(1, GrandExchangeOfferState.BOUGHT, 5678, 10, 10), NOW); // FILLED
        assertEquals(1, store.completedAwaitingCollection().size());
        assertEquals(5678, store.completedAwaitingCollection().get(0).getItemId());

        store.apply(sig(1, GrandExchangeOfferState.EMPTY, 5678, 10, 10), NOW); // collected
        assertTrue("collected offer drops out of awaiting-collection",
            store.completedAwaitingCollection().isEmpty());
    }

    @Test
    public void completedAwaitingCollection_includesCancelledPartial()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 3, 10), NOW); // PARTIAL_FILL
        store.apply(sig(0, GrandExchangeOfferState.CANCELLED_BUY, 1234, 3, 10), NOW); // CANCELLED_PARTIAL
        assertEquals("cancelled-partial has collectable fills and must trigger collect prompt",
            1, store.completedAwaitingCollection().size());
        assertEquals(1234, store.completedAwaitingCollection().get(0).getItemId());
    }

    @Test
    public void completedAwaitingCollection_excludesInFlightOffers()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW); // NEW
        store.apply(sig(1, GrandExchangeOfferState.BUYING, 5678, 3, 10), NOW); // PARTIAL_FILL
        assertTrue("in-flight offers have nothing to collect yet",
            store.completedAwaitingCollection().isEmpty());
    }

    @Test
    public void liveOffers_excludesTerminalRecords()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW); // NEW (live)
        store.apply(sig(1, GrandExchangeOfferState.SELLING, 5678, 0, 5), NOW); // NEW sell (live)

        assertEquals("both offers are live", 2, store.liveOffers().size());

        // Complete and collect the buy → terminal COLLECTED
        store.apply(sig(0, GrandExchangeOfferState.BOUGHT, 1234, 10, 10), NOW); // FILLED (still live)
        assertEquals("filled-but-uncollected buy is still live", 2, store.liveOffers().size());

        store.apply(sig(0, GrandExchangeOfferState.EMPTY, 1234, 10, 10), NOW); // COLLECTED (terminal)
        List<OfferRecord> live = store.liveOffers();
        assertEquals("collected offer drops out of live view", 1, live.size());
        assertEquals(5678, live.get(0).getItemId());
    }

    @Test
    public void liveOffers_isEmptyWhenNoOffers()
    {
        OfferStore store = new OfferStore();
        assertTrue(store.liveOffers().isEmpty());
    }

    @Test
    public void offerIds_areMonotonicAndUnique()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1, 0, 1), NOW);
        store.apply(sig(1, GrandExchangeOfferState.BUYING, 2, 0, 1), NOW);

        long a = store.bySlot(0).getOfferId();
        long b = store.bySlot(1).getOfferId();
        assertTrue(b > a);
    }

    @Test
    public void exportImport_roundTripsRecordsAndRebuildsSlotIndex()
    {
        OfferStore source = new OfferStore();
        source.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        source.apply(sig(1, GrandExchangeOfferState.BOUGHT, 5678, 10, 10), NOW); // FILLED (live)
        source.apply(sig(2, GrandExchangeOfferState.BUYING, 4321, 0, 10), NOW);
        source.apply(sig(2, GrandExchangeOfferState.CANCELLED_BUY, 4321, 0, 10), NOW); // CANCELLED_EMPTY (terminal, slot freed)

        List<OfferRecord> exported = source.export();

        OfferStore target = new OfferStore();
        target.importRecords(exported);

        assertEquals(source.allRecords().size(), target.allRecords().size());
        assertEquals(1234, target.bySlot(0).getItemId());
        assertEquals(5678, target.bySlot(1).getItemId());
        assertNull("terminal record's slot is not re-indexed", target.bySlot(2));
        assertEquals("terminal record is still retained", 1, target.forItem(4321).size());
    }

    @Test
    public void lossyImport_doesNotRecycleAnIdTheBackendAlreadyHoldsFillsUnder()
    {
        // The login reconcile drops terminal records past the retention window and
        // runs on every world hop, so an import is routinely a SUBSET of what the
        // store held. Seeding the counter from the survivors let it regress and
        // remint an id the backend still has fills recorded against.
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        store.apply(sig(1, GrandExchangeOfferState.BUYING, 5678, 0, 10), NOW);
        long prunedId = store.bySlot(1).getOfferId();

        List<OfferRecord> survivors = new ArrayList<>();
        for (OfferRecord r : store.export())
        {
            if (r.getOfferId() != prunedId)
            {
                survivors.add(r);
            }
        }
        store.importRecords(survivors);

        store.apply(sig(2, GrandExchangeOfferState.BUYING, 9999, 0, 10), NOW);
        assertTrue("id counter must not regress past a pruned record",
            store.bySlot(2).getOfferId() > prunedId);
    }

    @Test
    public void importRecords_reseedsNextOfferIdAboveMax()
    {
        OfferStore source = new OfferStore();
        source.apply(sig(0, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        source.apply(sig(1, GrandExchangeOfferState.BUYING, 5678, 0, 10), NOW);
        long maxId = source.bySlot(1).getOfferId();

        OfferStore target = new OfferStore();
        target.importRecords(source.export());

        // A fresh offer placed after import must get a non-colliding id above the max.
        target.apply(sig(3, GrandExchangeOfferState.BUYING, 9999, 0, 10), NOW);
        long newId = target.bySlot(3).getOfferId();
        assertTrue("new id (" + newId + ") must exceed imported max (" + maxId + ")", newId > maxId);

        for (OfferRecord r : target.allRecords())
        {
            if (r.getItemId() != 9999)
            {
                assertNotEquals("imported ids are preserved, not reused", newId, r.getOfferId());
            }
        }
    }

    @Test
    public void correctCreatedAt_replacesTimestampPreservingSlotIndex()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(2, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        long offerId = store.bySlot(2).getOfferId();

        store.correctCreatedAt(offerId, 42L);

        OfferRecord corrected = store.bySlot(2);
        assertEquals("createdAt is replaced", 42L, corrected.getCreatedAtMillis());
        assertEquals("same offerId after correction", offerId, corrected.getOfferId());
        assertEquals("slot index preserved", Integer.valueOf(2), corrected.getSlot());
    }

    @Test
    public void correctCreatedAt_unknownOfferId_isNoOp()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(2, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        long before = store.bySlot(2).getCreatedAtMillis();

        store.correctCreatedAt(999_999L, 42L);

        assertEquals("no record changed for unknown id", before, store.bySlot(2).getCreatedAtMillis());
    }

    @Test
    public void correctActivityAt_restoresEffectiveLastActivity()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(2, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        long offerId = store.bySlot(2).getOfferId();
        assertEquals("freshly seen offer anchors activity to now", NOW,
            store.bySlot(2).getEffectiveLastActivityAtMillis());

        store.correctActivityAt(offerId, 42L);

        assertEquals("activity restored to the older value", 42L,
            store.bySlot(2).getEffectiveLastActivityAtMillis());
        assertEquals("slot index preserved", Integer.valueOf(2), store.bySlot(2).getSlot());
    }

    @Test
    public void correctActivityAt_unknownOfferId_isNoOp()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(2, GrandExchangeOfferState.BUYING, 1234, 0, 10), NOW);
        long before = store.bySlot(2).getEffectiveLastActivityAtMillis();

        store.correctActivityAt(999_999L, 42L);

        assertEquals("no record changed for unknown id", before,
            store.bySlot(2).getEffectiveLastActivityAtMillis());
    }


    /** Two equal-looking orders in one slot, the collect between them unseen. */
    private static List<OfferEvent> swapUnseen(OfferStore store, OfferSignal before, OfferSignal after)
    {
        store.apply(before, NOW);
        List<OfferEvent> events = new ArrayList<>();
        store.addListener(events::add);
        store.apply(after, NOW + 1);
        return events;
    }

    @Test
    public void moreFilledThanTheOldOrdersSize_isANewOrderCountedInFull()
    {
        OfferStore store = new OfferStore();
        List<OfferEvent> events = swapUnseen(store, sig(3, GrandExchangeOfferState.BOUGHT, 556, 30, 30),
            sig(3, GrandExchangeOfferState.BOUGHT, 556, 50, 50));

        assertEquals("both orders keep their own record", 2, store.forItem(556).size());
        assertEquals(50, store.bySlot(3).getTotalQuantity());
        assertEquals(50, store.bySlot(3).getFilledQuantity());
        OfferEvent fill = events.get(events.size() - 1);
        assertEquals(store.bySlot(3).getOfferId(), fill.record.getOfferId());
        assertEquals(50, fill.newlyFilledQuantity);
        assertEquals(5_000L, fill.newlySpent);
    }

    @Test
    public void partFilledOrderReplacedByABiggerOne_keepsItsOwnFills()
    {
        OfferStore store = new OfferStore();
        List<OfferEvent> events = swapUnseen(store, sig(3, GrandExchangeOfferState.SELLING, 556, 10, 30),
            sig(3, GrandExchangeOfferState.SELLING, 556, 31, 100));

        assertEquals(31, events.get(events.size() - 1).newlyFilledQuantity);
        OfferRecord old = store.forItem(556).stream()
            .filter(r -> r.getTotalQuantity() == 30).findFirst().orElseThrow(AssertionError::new);
        assertEquals(10, old.getFilledQuantity());
        assertNull("the old order no longer holds the slot", old.getSlot());
    }

    @Test
    public void changedSizeOrPriceAlone_staysTheSameOrder()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(0, GrandExchangeOfferState.BUYING, 536, 3027, 7500), NOW);
        long id = store.bySlot(0).getOfferId();
        List<OfferEvent> events = new ArrayList<>();
        store.addListener(events::add);

        store.apply(new OfferSignal(0, GrandExchangeOfferState.BUYING, 536, "i536", 11584, 103, 7500, 750_000L), NOW);

        assertEquals(id, store.bySlot(0).getOfferId());
        store.apply(new OfferSignal(0, GrandExchangeOfferState.BUYING, 536, "i536", 11584, 103, 7600, 760_000L), NOW);
        assertEquals("still one order past the old size", id, store.bySlot(0).getOfferId());
        assertEquals(4573, events.stream().mapToInt(e -> e.newlyFilledQuantity).sum());
    }

    @Test
    public void cancelPastTheOldSize_stillRecordsItsFills()
    {
        OfferStore store = new OfferStore();
        List<OfferEvent> events = swapUnseen(store, sig(3, GrandExchangeOfferState.BUYING, 556, 30, 30),
            sig(3, GrandExchangeOfferState.CANCELLED_BUY, 556, 50, 90));

        assertEquals(1, events.size());
        assertEquals(20, events.get(0).newlyFilledQuantity);
        assertEquals("the size comes along with the fills", 90, store.bySlot(3).getTotalQuantity());
    }

    @Test
    public void staleRecordRestoredOverACountedReplacement_reportsNothingAgain()
    {
        OfferStore store = new OfferStore();
        store.apply(sig(3, GrandExchangeOfferState.BOUGHT, 556, 30, 30), NOW);
        List<OfferRecord> stale = store.export();
        store.apply(sig(3, GrandExchangeOfferState.BUYING, 556, 50, 90), NOW);
        List<OfferEvent> events = new ArrayList<>();
        store.addListener(events::add);

        store.importRecords(stale);
        store.apply(sig(3, GrandExchangeOfferState.BUYING, 556, 50, 90), NOW);
        assertTrue("no placement row for an order already filling",
            events.stream().noneMatch(e -> e.kind == OfferTransition.Kind.PLACED));
        assertEquals(0, events.stream().mapToInt(e -> e.newlyFilledQuantity).sum());

        store.apply(sig(3, GrandExchangeOfferState.BUYING, 556, 60, 90), NOW);
        assertEquals("only what is new", 10, events.stream().mapToInt(e -> e.newlyFilledQuantity).sum());
    }

    @Test
    public void recordAlreadyOverfilledByAnOlderVersion_isNotCountedAgain()
    {
        OfferStore store = new OfferStore();
        store.importRecords(java.util.Collections.singletonList(
            OfferRecord.newOffer(7L, 3, 556, "i556", true, 30, 100, NOW).withFill(50, 5_000L, OfferState.FILLED, NOW)));
        List<OfferEvent> events = new ArrayList<>();
        store.addListener(events::add);

        store.apply(sig(3, GrandExchangeOfferState.BUYING, 556, 50, 90), NOW);

        assertEquals("no second id for the same order", 7L, store.bySlot(3).getOfferId());
        assertEquals(90, store.bySlot(3).getTotalQuantity());
        assertEquals(0, events.stream().mapToInt(e -> e.newlyFilledQuantity).sum());
    }

    private static int reported(OfferStore store, OfferSignal... signals)
    {
        int[] sum = {0};
        store.addListener(e -> sum[0] += e.newlyFilledQuantity);
        for (OfferSignal s : signals)
        {
            store.apply(s, NOW);
        }
        return sum[0];
    }

    @Test
    public void replacementNoticedLate_neverCountsMoreThanWasBought()
    {
        int counted = reported(new OfferStore(),
            sig(0, GrandExchangeOfferState.BUYING, 556, 10, 30),
            sig(0, GrandExchangeOfferState.BUYING, 556, 20, 50),
            sig(0, GrandExchangeOfferState.BUYING, 556, 40, 50),
            sig(0, GrandExchangeOfferState.BOUGHT, 556, 50, 50));
        assertTrue("60 were bought, counted " + counted, counted <= 60);
    }

    @Test
    public void replacementFirstSeenWithFewerFills_isCountedInFull()
    {
        OfferStore store = new OfferStore();
        assertEquals(130, reported(store,
            sig(1, GrandExchangeOfferState.SOLD, 556, 30, 30),
            sig(1, GrandExchangeOfferState.SELLING, 556, 0, 100),
            sig(1, GrandExchangeOfferState.SELLING, 556, 25, 100),
            sig(1, GrandExchangeOfferState.SOLD, 556, 100, 100)));
        OfferRecord old = store.forItem(556).stream()
            .filter(r -> r.getTotalQuantity() == 30).findFirst().orElseThrow(AssertionError::new);
        assertEquals("the finished sell keeps its own count", 30, old.getFilledQuantity());
    }

    @Test
    public void fewerFillsAtTheSameSize_staysTheSameOrder()
    {
        OfferStore store = new OfferStore();
        assertEquals(35, reported(store,
            sig(1, GrandExchangeOfferState.SELLING, 556, 30, 100),
            sig(1, GrandExchangeOfferState.SELLING, 556, 20, 100),
            sig(1, GrandExchangeOfferState.SELLING, 556, 35, 100)));
        assertEquals(1, store.forItem(556).size());
    }

    @Test
    public void sellCancelledPastTheOldSize_collectsSoTheNextSellCounts()
    {
        OfferStore store = new OfferStore();
        reported(store, sig(1, GrandExchangeOfferState.SOLD, 556, 30, 30),
            sig(1, GrandExchangeOfferState.CANCELLED_SELL, 556, 50, 90),
            sig(1, GrandExchangeOfferState.EMPTY, 556, 50, 90));
        assertFalse(store.hasActiveSellOfferForItem(556));
        assertEquals(40, reported(store, sig(1, GrandExchangeOfferState.SELLING, 556, 40, 60)));
    }

    @Test
    public void overfilledSellFromAnOlderVersion_canBeCollected()
    {
        OfferStore store = new OfferStore();
        store.importRecords(java.util.Collections.singletonList(
            OfferRecord.newOffer(7L, 1, 556, "i556", false, 30, 100, NOW).withFill(50, 5_000L, OfferState.FILLED, NOW)));
        reported(store, sig(1, GrandExchangeOfferState.EMPTY, 556, 50, 30));
        assertFalse(store.hasActiveSellOfferForItem(556));
    }

    @Test
    public void isReplacedBy_needsAnActiveOrderWithAKnownSize()
    {
        OfferRecord sell = OfferRecord.newOffer(7L, 1, 556, "i556", false, 30, 100, NOW)
            .withFill(10, 1_000L, OfferState.PARTIAL_FILL, NOW);
        assertTrue(sell.isReplacedBy(sig(1, GrandExchangeOfferState.SELLING, 556, 9, 50)));
        assertFalse("equal fills are no proof", sell.isReplacedBy(sig(1, GrandExchangeOfferState.SELLING, 556, 10, 50)));
        assertFalse("unknown size", sell.isReplacedBy(sig(1, GrandExchangeOfferState.SELLING, 556, 0, 0)));
        assertFalse("cancelled", sell.isReplacedBy(sig(1, GrandExchangeOfferState.CANCELLED_SELL, 556, 40, 50)));
        assertFalse("collected slot", sell.isReplacedBy(sig(1, GrandExchangeOfferState.EMPTY, 556, 40, 30)));
    }

    @Test
    public void replacedSell_isNotLeftActive()
    {
        for (int[] seen : new int[][]{{30, 0, 100}, {0, 0, 50}, {10, 10, 50}})
        {
            OfferStore store = new OfferStore();
            int size = seen[2];
            assertEquals(seen[0] + size, reported(store,
                sig(1, seen[0] == 30 ? GrandExchangeOfferState.SOLD : GrandExchangeOfferState.SELLING, 556, seen[0], 30),
                sig(1, GrandExchangeOfferState.SELLING, 556, seen[1], size),
                sig(1, GrandExchangeOfferState.SELLING, 556, 40, size),
                sig(1, GrandExchangeOfferState.SOLD, 556, size, size),
                sig(1, GrandExchangeOfferState.EMPTY, 556, size, size)));
            assertFalse("sizes " + java.util.Arrays.toString(seen), store.hasActiveSellOfferForItem(556));
        }
    }
}
