package com.flipsmart.trading;

import com.flipsmart.FlipSmartApiClient;
import com.flipsmart.PlayerSession;
import com.flipsmart.api.dto.Dtos.TransactionRequest;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.domain.offer.OfferTransition;

import net.runelite.api.GrandExchangeOfferState;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Send-layer behaviour of the round-trip guard: a duplicate/phantom closing fill that the
 * peek-based dedup cannot catch must not be forwarded to the backend (#1054).
 */
public class TransactionLoggerTest
{
    private static final String RSN = "Zezima";
    private static final int ITEM = 4151;

    private FlipSmartApiClient apiClient;
    private TransactionLogger logger;
    private RoundTripLedger ledger;

    @Before
    public void setUp()
    {
        apiClient = mock(FlipSmartApiClient.class);
        when(apiClient.recordTransactionAsync(any(TransactionRequest.class)))
            .thenReturn(CompletableFuture.completedFuture(null));
        PlayerSession session = mock(PlayerSession.class);
        when(session.getRecommendedPrice(anyInt())).thenReturn(null);
        ledger = new RoundTripLedger();
        logger = new TransactionLogger(apiClient, session, () -> Optional.of(RSN), ledger);
    }

    /** A fully-filled offer whose only fill delivery carries the whole quantity. */
    private OfferRecord completed(long offerId, int slot, boolean buy, int qty, int price, long createdAt)
    {
        return OfferRecord.newOffer(offerId, slot, ITEM, "Abyssal whip", buy, qty, price, createdAt)
            .withFill(qty, (long) qty * price, OfferState.FILLED, createdAt + 1);
    }

    private void deliverFill(OfferRecord r, int newlyFilled, long newlySpent)
    {
        logger.onOfferEvent(new OfferEvent(OfferTransition.Kind.COMPLETED, r, newlyFilled, newlySpent, 1, r.getSlot()));
    }

    private List<TransactionRequest> sentRequests(int expectedCount)
    {
        ArgumentCaptor<TransactionRequest> cap = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(apiClient, times(expectedCount)).recordTransactionAsync(cap.capture());
        return cap.getAllValues();
    }

    @Test
    public void duplicateClosingFill_underChurnedOfferId_isNotForwarded()
    {
        // Clean lot on slot 0: buy 10 then sell 10 closes the cycle.
        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        deliverFill(completed(2L, 0, false, 10, 110, 2_000L), 10, 1_100L);

        // The exact closing sell is re-delivered under a CHURNED offer_id (a Collect re-detect):
        // same slot + cumulative, new offer_id + timestamp. The peek-based dedup can't catch it —
        // the real close already advanced the cycle, so this fill peeks a different round-trip id
        // and its normalized key differs. Only the ledger guard recognises it.
        deliverFill(completed(3L, 0, false, 10, 110, 3_000L), 10, 1_100L);

        // Two sends (buy + sell), not three — the phantom was dropped.
        List<TransactionRequest> sent = sentRequests(2);
        assertEquals("buy and sell of the one lot both forwarded", 2, sent.size());
        assertEquals("buy and sell share the round trip id",
            sent.get(0).roundTripId, sent.get(1).roundTripId);
    }

    @Test
    public void fillsOfADismissedListingStayOutOfTheNextRoundTrip()
    {
        deliverFill(completed(1L, 0, true, 100, 10, 1_000L), 100, 1_000L);
        ledger.forget(RSN, ITEM);
        deliverFill(completed(2L, 1, true, 250, 10, 2_000L), 250, 2_500L);
        deliverFill(completed(3L, 0, false, 100, 11, 1_500L).withDismissed(true), 100, 1_100L);
        assertEquals(250, ledger.heldQuantity(RSN, ITEM));
        deliverFill(completed(4L, 2, false, 250, 11, 3_000L), 250, 2_750L);

        List<TransactionRequest> sent = sentRequests(4);
        assertEquals("the old listing keeps the id of the buy it came from",
            sent.get(0).roundTripId, sent.get(2).roundTripId);
        assertEquals(sent.get(1).roundTripId, sent.get(3).roundTripId);
        assertEquals(0, ledger.heldQuantity(RSN, ITEM));
    }

    @Test
    public void timeframeSupplier_tagsRecordedTransactions()
    {
        logger.setTimeframeSupplier(() -> "12h");
        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        assertEquals("configured timeframe is tagged on the transaction",
            "12h", sentRequests(1).get(0).timeframe);
    }

    @Test
    public void noTimeframeSupplier_leavesTransactionUntagged()
    {
        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        assertEquals("untagged by default", null, sentRequests(1).get(0).timeframe);
    }

    @Test
    public void genuineRepeatRoundTrip_forwardsEveryFill()
    {
        // buy -> sell (closes) -> genuine new buy (opens next cycle) -> sell (closes) on the same slot.
        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        deliverFill(completed(2L, 0, false, 10, 110, 2_000L), 10, 1_100L);
        deliverFill(completed(3L, 0, true, 10, 100, 3_000L), 10, 1_000L);
        deliverFill(completed(4L, 0, false, 10, 110, 4_000L), 10, 1_100L);

        // All four forwarded — the guard only suppresses an immediate byte-identical re-delivery,
        // never a genuine repeat separated by a real intervening fill.
        List<TransactionRequest> sent = sentRequests(4);
        assertEquals(4, sent.size());
        assertEquals("first lot's buy and sell share a cycle",
            sent.get(0).roundTripId, sent.get(1).roundTripId);
        assertEquals("second lot's buy and sell share a cycle",
            sent.get(2).roundTripId, sent.get(3).roundTripId);
        assertEquals("the two round trips get distinct ids",
            (int) sent.get(0).roundTripId + 1, (int) sent.get(2).roundTripId);
    }

    @Test
    public void concurrentSameItemTwoSlots_forwardsBothClosingFills()
    {
        // Two open buys of the same item in different slots — one round trip across slots.
        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        deliverFill(completed(2L, 1, true, 5, 100, 1_500L), 5, 500L);
        // Liquidate both; the guard must not treat the slot-1 close as a duplicate of the slot-0 one.
        deliverFill(completed(3L, 0, false, 10, 110, 2_000L), 10, 1_100L);
        deliverFill(completed(4L, 1, false, 5, 110, 2_500L), 5, 550L);

        List<TransactionRequest> sent = sentRequests(4);
        assertEquals("all four fills across two slots forwarded", 4, sent.size());
    }

    @Test
    public void recordOfflineSellFill_postsFillWithDeterministicKey()
    {
        OfferRecord sell = completed(87L, 0, false, 10, 110, 2_000L);
        logger.recordOfflineSellFill(sell);

        TransactionRequest t = sentRequests(1).get(0);
        assertEquals("must be a sell", false, t.isBuy);
        assertEquals("full offline-collected quantity", 10, t.quantity);
        assertEquals("price from spent / filled", 110, t.pricePerItem);
        assertEquals("canonical FILL idempotency key",
            TransactionLogger.idempotencyKey(RSN, sell, TransactionLogger.Type.FILL), t.idempotencyKey);
    }

    @Test
    public void recordOfflineSellFill_ignoresBuyAndZeroFill()
    {
        logger.recordOfflineSellFill(completed(1L, 0, true, 10, 100, 1_000L));
        logger.recordOfflineSellFill(
            OfferRecord.newOffer(2L, 0, ITEM, "Abyssal whip", false, 10, 110, 2_000L));
        verify(apiClient, never()).recordTransactionAsync(any(TransactionRequest.class));
    }

    @Test
    public void sellFill_firesSessionRefreshCallback_butBuyDoesNot()
    {
        int[] fired = {0};
        logger.setOnSellRecorded(() -> fired[0]++);

        deliverFill(completed(1L, 0, true, 10, 100, 1_000L), 10, 1_000L);
        assertEquals("a buy fill does not refresh session P&L", 0, fired[0]);

        deliverFill(completed(2L, 0, false, 10, 110, 2_000L), 10, 1_100L);
        assertEquals("a sell fill refreshes session P&L once the push resolves", 1, fired[0]);
    }

    private OfferRecord partial(long offerId, int slot, boolean buy, int filled, int total, OfferState state)
    {
        return OfferRecord.newOffer(offerId, slot, ITEM, "Abyssal whip", buy, total, 100, offerId * 1_000L)
            .withFill(filled, filled * 100L, OfferState.PARTIAL_FILL, offerId * 1_000L + 1)
            .withState(state, offerId * 1_000L + 2);
    }

    private void deliver(OfferTransition.Kind kind, OfferRecord r, int newlyFilled)
    {
        logger.onOfferEvent(new OfferEvent(kind, r, newlyFilled, newlyFilled * 100L, 1, 1));
    }

    /** The offer that takes a slot over once the previous one is collected. */
    private void deliverNextInSlot(OfferRecord r)
    {
        logger.onOfferEvent(new OfferEvent(OfferTransition.Kind.COMPLETED, r, r.getFilledQuantity(),
            r.getSpent(), 2, r.getSlot()));
    }

    /**
     * Buy 100, sell 40, end that sell with no further fill, relist the other 60 in the same slot,
     * then flip the item again. The relisted offer counts from zero, so it must not be measured
     * against the 40 the finished offer had reached.
     */
    private void assertRelistClosesTheCycle(boolean cancelObserved)
    {
        deliverFill(completed(1L, 0, true, 100, 100, 1_000L), 100, 10_000L);
        deliver(OfferTransition.Kind.FILLED_DELTA, partial(2L, 1, false, 40, 100, OfferState.PARTIAL_FILL), 40);
        if (cancelObserved)
        {
            deliver(OfferTransition.Kind.CANCELLED, partial(2L, 1, false, 40, 100, OfferState.CANCELLED_PARTIAL), 0);
        }
        deliver(OfferTransition.Kind.COLLECTED, partial(2L, 1, false, 40, 100, OfferState.COLLECTED), 0);
        deliverNextInSlot(completed(3L, 1, false, 60, 100, 3_000L));
        deliverNextInSlot(completed(4L, 0, true, 100, 100, 4_000L));

        List<TransactionRequest> sent = sentRequests(4);
        assertEquals("the relisted sell belongs to the first flip",
            sent.get(0).roundTripId, sent.get(2).roundTripId);
        assertEquals("the next flip gets its own id",
            sent.get(0).roundTripId + 1, (int) sent.get(3).roundTripId);
    }

    @Test
    public void relistAfterACancelWithNoNewFill_closesTheCycle()
    {
        assertRelistClosesTheCycle(true);
    }

    @Test
    public void relistAfterACollectWithNoObservedCancel_closesTheCycle()
    {
        assertRelistClosesTheCycle(false);
    }

    private static OfferSignal signal(int slot, GrandExchangeOfferState state, int sold, int total)
    {
        return new OfferSignal(slot, state, ITEM, "Abyssal whip", total, 100, sold, sold * 100L);
    }

    private List<Integer> fillIdsSentBy(java.util.function.Consumer<OfferStore> trades)
    {
        OfferStore store = new OfferStore();
        store.addListener(logger::onOfferEvent);
        trades.accept(store);
        ArgumentCaptor<TransactionRequest> cap = ArgumentCaptor.forClass(TransactionRequest.class);
        verify(apiClient, org.mockito.Mockito.atLeastOnce()).recordTransactionAsync(cap.capture());
        return cap.getAllValues().stream()
            .filter(t -> t.idempotencyKey.contains(":FILL:"))
            .map(t -> (int) t.roundTripId)
            .collect(java.util.stream.Collectors.toList());
    }

    private static void apply(OfferStore store, int slot, GrandExchangeOfferState state, int sold, int total)
    {
        store.apply(signal(slot, state, sold, total), 1_000L);
    }

    private static void buyTwo(OfferStore store)
    {
        apply(store, 0, GrandExchangeOfferState.BUYING, 0, 2);
        apply(store, 0, GrandExchangeOfferState.BOUGHT, 2, 2);
        apply(store, 0, GrandExchangeOfferState.EMPTY, 0, 0);
    }

    private static void sellOne(OfferStore store)
    {
        apply(store, 1, GrandExchangeOfferState.SELLING, 0, 1);
        apply(store, 1, GrandExchangeOfferState.SOLD, 1, 1);
        apply(store, 1, GrandExchangeOfferState.EMPTY, 0, 0);
    }

    /** Through the real store: two flips back to back, each sell cancelled part-filled and relisted. */
    @Test
    public void backToBackFlipsWithRelistedSells_getDifferentIds()
    {
        List<Integer> ids = fillIdsSentBy(store ->
        {
            for (int flip = 0; flip < 2; flip++)
            {
                buyTwo(store);
                apply(store, 1, GrandExchangeOfferState.SELLING, 0, 2);
                apply(store, 1, GrandExchangeOfferState.SELLING, 1, 2);
                apply(store, 1, GrandExchangeOfferState.CANCELLED_SELL, 1, 2);
                apply(store, 1, GrandExchangeOfferState.EMPTY, 0, 0);
                sellOne(store);
            }
        });
        assertEquals("every fill sent, one id per flip", java.util.Arrays.asList(1, 1, 1, 2, 2, 2), ids);
    }

    /** Same size, price and slot: nothing but the slot turning over tells the two sells apart. */
    @Test
    public void identicalSellsInOneSlot_areAllForwarded()
    {
        List<Integer> ids = fillIdsSentBy(store ->
        {
            for (int flip = 0; flip < 2; flip++)
            {
                buyTwo(store);
                sellOne(store);
                sellOne(store);
            }
        });
        assertEquals("every fill sent, one id per flip", java.util.Arrays.asList(1, 1, 1, 2, 2, 2), ids);
    }
}
