package com.flipsmart.trading;

import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;

import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RoundTripLedgerTest
{
    private static final String RSN = "Zezima";
    private static final int ITEM = 4151;

    private RoundTripLedger ledger;

    @Before
    public void setUp()
    {
        ledger = new RoundTripLedger();
    }

    @Test
    public void basis_isWeightedAcrossTheOpenCycle()
    {
        ledger.recordBuyBasis(RSN, ITEM, 10, 100);
        ledger.recordBuyBasis(RSN, ITEM, 10, 140);

        assertEquals(Long.valueOf(120), ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void basis_survivesAnExportImportRoundTrip()
    {
        // Persistence is the only thing that carries a position across a restart, and a position
        // whose basis does not come with it silently falls back to averaging across closed flips.
        ledger.recordFill(RSN, ITEM, true, 10);
        ledger.recordBuyBasis(RSN, ITEM, 10, 1736);

        RoundTripLedger restored = new RoundTripLedger();
        restored.importState(RSN, ledger.export(RSN));

        assertEquals("held quantity survives", 10, restored.heldQuantity(RSN, ITEM));
        assertEquals("so must the basis it depends on",
            Long.valueOf(1736), restored.currentBasis(RSN, ITEM, 0));
    }

    /**
     * Production case (Granite hammer): one bought on 8/4 left without a tracked sell, so held never
     * returned to zero and the cycle stayed open. Five more bought on 10/16 were priced at the
     * six-unit average, showing a 473k/item loss on a sell that was really +134k/item.
     */
    @Test
    public void basis_forAQuantityUsesTheMostRecentLotsCoveringIt()
    {
        ledger.recordBuyBasis(RSN, ITEM, 1, 11_323_273);
        for (int i = 0; i < 5; i++)
        {
            ledger.recordBuyBasis(RSN, ITEM, 1, 7_680_292);
        }

        assertEquals("selling 5 is priced by the 5 most recent buys",
            Long.valueOf(7_680_292), ledger.currentBasis(RSN, ITEM, 5));
        assertEquals("the whole cycle still averages every buy",
            Long.valueOf(8_287_456), ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void basis_forAQuantityProRatesTheLotStraddlingTheBoundary()
    {
        ledger.recordBuyBasis(RSN, ITEM, 10, 100);
        ledger.recordBuyBasis(RSN, ITEM, 4, 200);

        assertEquals("4 @ 200 + 2 of the older lot @ 100",
            Long.valueOf(167), ledger.currentBasis(RSN, ITEM, 6));
        assertEquals("asking for more than the cycle bought is capped at the cycle",
            ledger.currentBasis(RSN, ITEM, 0), ledger.currentBasis(RSN, ITEM, 50));
    }

    @Test
    public void basis_forAQuantityPricesBuysOlderThanTheRetainedLotsFromTheTotals()
    {
        // A blob persisted before lots were tracked carries totals only; buys after the upgrade are
        // lots. Anything the lots can't cover is priced from what the totals hold beyond them.
        Map<Integer, RoundTripLedger.Entry> legacy = new HashMap<>();
        RoundTripLedger.Entry e = new RoundTripLedger.Entry(10, 1);
        e.boughtQuantity = 10;
        e.boughtSpent = 1_000;
        legacy.put(ITEM, e);
        ledger.importState(RSN, legacy);

        ledger.recordBuyBasis(RSN, ITEM, 2, 400);

        assertEquals(Long.valueOf(400), ledger.currentBasis(RSN, ITEM, 2));
        assertEquals("2 @ 400 + 2 legacy @ 100", Long.valueOf(250), ledger.currentBasis(RSN, ITEM, 4));
    }

    @Test
    public void basis_forAQuantityKeepsItsLotsBoundedWithoutLosingTheirCost()
    {
        for (int i = 1; i <= 500; i++)
        {
            ledger.recordBuyBasis(RSN, ITEM, 1, i);
        }

        assertEquals("newest 3 lots: 500, 499, 498", Long.valueOf(499), ledger.currentBasis(RSN, ITEM, 3));
        assertEquals("evicted lots still count via the totals", Long.valueOf(251), ledger.currentBasis(RSN, ITEM, 0));
        assertTrue(ledger.export(RSN).get(ITEM).recentLots.size() <= 64);
    }

    @Test
    public void basis_forAQuantityForgetsLotsWhenTheCycleCloses()
    {
        ledger.recordBuyBasis(RSN, ITEM, 10, 100);
        ledger.recordFill(RSN, ITEM, true, 10);
        ledger.recordFill(RSN, ITEM, false, 10);
        ledger.recordBuyBasis(RSN, ITEM, 5, 200);

        assertEquals(Long.valueOf(200), ledger.currentBasis(RSN, ITEM, 10));
    }

    @Test
    public void basis_lotsSurviveAnExportImportRoundTrip()
    {
        ledger.recordBuyBasis(RSN, ITEM, 1, 11_323_273);
        ledger.recordBuyBasis(RSN, ITEM, 5, 7_680_292);

        RoundTripLedger restored = new RoundTripLedger();
        restored.importState(RSN, ledger.export(RSN));

        assertEquals(Long.valueOf(7_680_292), restored.currentBasis(RSN, ITEM, 5));
    }

    @Test
    public void basis_lotsSurviveTheGsonPersistenceBlob()
    {
        ledger.recordBuyBasis(RSN, ITEM, 1, 11_323_273);
        ledger.recordBuyBasis(RSN, ITEM, 5, 7_680_292);
        com.google.gson.Gson gson = new com.google.gson.Gson();
        java.lang.reflect.Type type =
            new com.google.gson.reflect.TypeToken<Map<Integer, RoundTripLedger.Entry>>(){}.getType();

        RoundTripLedger restored = new RoundTripLedger();
        restored.importState(RSN, gson.fromJson(gson.toJson(ledger.export(RSN)), type));

        assertEquals(Long.valueOf(7_680_292), restored.currentBasis(RSN, ITEM, 5));
    }

    @Test
    public void basis_isAbsentBeforeAnyBuy()
    {
        assertNull("an untouched item has no basis", ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void basis_resetsWhenTheCycleCloses()
    {
        ledger.recordBuyBasis(RSN, ITEM, 10, 100);
        ledger.recordFill(RSN, ITEM, true, 10);
        ledger.recordFill(RSN, ITEM, false, 10);   // fully liquidated: cycle closes

        assertNull("a closed cycle carries no basis", ledger.currentBasis(RSN, ITEM, 0));

        ledger.recordBuyBasis(RSN, ITEM, 5, 200);
        assertEquals("the next cycle starts clean",
            Long.valueOf(200), ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void basis_survivesAPartialLiquidation()
    {
        ledger.recordBuyBasis(RSN, ITEM, 10, 100);
        ledger.recordFill(RSN, ITEM, true, 10);
        ledger.recordFill(RSN, ITEM, false, 3);    // holdings still 7, cycle stays open

        assertEquals("a partial sell does not disturb the buy-side basis",
            Long.valueOf(100), ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void basis_ignoresAZeroPrice()
    {
        // A placement row carries no price; folding it in would drag the average toward zero.
        ledger.recordBuyBasis(RSN, ITEM, 10, 0);

        assertNull("a priceless fill contributes no basis", ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void cleanTwoCycleSequence_producesTwoDistinctIds()
    {
        int buyLow = ledger.recordFill(RSN, ITEM, true, 10);
        int sellLow = ledger.recordFill(RSN, ITEM, false, 10);
        int buyHigh = ledger.recordFill(RSN, ITEM, true, 10);
        int sellHigh = ledger.recordFill(RSN, ITEM, false, 10);

        assertEquals("buy and sell of the same lot share the cycle", buyLow, sellLow);
        assertEquals("buy and sell of the second lot share the cycle", buyHigh, sellHigh);
        assertNotEquals("liquidating the first lot starts a new cycle for the second",
            sellLow, buyHigh);
    }

    @Test
    public void partialFillsWithinACycle_shareTheSameId()
    {
        int fill1 = ledger.recordFill(RSN, ITEM, true, 3);
        int fill2 = ledger.recordFill(RSN, ITEM, true, 2);
        int sellPartial = ledger.recordFill(RSN, ITEM, false, 4);
        int sellRest = ledger.recordFill(RSN, ITEM, false, 1);

        assertEquals(fill1, fill2);
        assertEquals(fill1, sellPartial);
        assertEquals(fill1, sellRest);
    }

    @Test
    public void overSell_isTreatedAsLiquidationAndStartsNewCycle()
    {
        int buy = ledger.recordFill(RSN, ITEM, true, 5);
        // Sells more than the ledger has recorded as held (e.g. externally-sourced stock) —
        // still closes the cycle rather than leaving heldQuantity permanently negative.
        int oversell = ledger.recordFill(RSN, ITEM, false, 8);
        assertEquals(buy, oversell);

        int nextBuy = ledger.recordFill(RSN, ITEM, true, 1);
        assertNotEquals("the cycle after an over-sell is a fresh one", oversell, nextBuy);
    }

    @Test
    public void oversellPastZeroDoesNotRepeatedlyReclose()
    {
        // A fully-liquidated position (held at zero) that keeps receiving sell fills — overselling
        // externally-sourced stock, or a ledger drifted low — must not re-close the cycle on every
        // fill and run the round-trip id away.
        ledger.recordFillGuarded(RSN, ITEM, 0, true, 5, 5, true);
        int sell = ledger.recordFillGuarded(RSN, ITEM, 0, false, 5, 5, true).roundTripId;   // held 5 -> 0: one genuine close
        int afterFirstClose = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("the genuine liquidation closes the cycle once", sell, afterFirstClose);

        // Extra sell fills arriving while held is already zero must NOT advance the cycle again.
        ledger.recordFillGuarded(RSN, ITEM, 1, false, 100, 100, false);
        ledger.recordFillGuarded(RSN, ITEM, 1, false, 100, 200, false);
        assertEquals("overselling past zero does not repeatedly re-close the cycle",
            afterFirstClose, (int) ledger.peekRoundTripId(RSN, ITEM));
    }

    @Test
    public void duplicateSellFill_cannotPrematurelyAdvanceCycle()
    {
        // One clean lot on slot 0: buy 10, sell 10 — held returns to zero, cycle closes.
        int buy = ledger.recordFillGuarded(RSN, ITEM, 0, true, 10, 10, true).roundTripId;
        int sell = ledger.recordFillGuarded(RSN, ITEM, 0, false, 10, 10, true).roundTripId;
        assertEquals("buy and sell of one lot share the round trip", buy, sell);

        int afterLiquidation = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("a clean liquidation opens the next cycle", sell, afterLiquidation);

        // A phantom re-delivery of the exact closing sell (same slot + direction + cumulative) reaches
        // the ledger before client-side suppression catches it. It must NOT drive held negative and
        // advance the cycle a second time.
        int phantom = ledger.recordFillGuarded(RSN, ITEM, 0, false, 10, 10, true).roundTripId;
        assertEquals("the duplicate is ignored and returns the still-open cycle id",
            afterLiquidation, phantom);
        assertEquals("the duplicate did not advance the cycle",
            afterLiquidation, (int) ledger.peekRoundTripId(RSN, ITEM));

        // The next genuine buy opens the un-poisoned cycle the phantom tried to skip past.
        int nextBuy = ledger.recordFillGuarded(RSN, ITEM, 0, true, 10, 10, true).roundTripId;
        assertEquals("the round trip after a phantom is the one the phantom tried to skip",
            afterLiquidation, nextBuy);
    }

    @Test
    public void concurrentSameItemInTwoSlots_shareCycleAndAreNotFalselyDeduped()
    {
        int buyA = ledger.recordFillGuarded(RSN, ITEM, 0, true, 10, 10, true).roundTripId;
        int buyB = ledger.recordFillGuarded(RSN, ITEM, 1, true, 5, 5, true).roundTripId;
        assertEquals("two open buys of the same item are one round trip", buyA, buyB);

        int sellA = ledger.recordFillGuarded(RSN, ITEM, 0, false, 10, 10, true).roundTripId;
        assertEquals("selling one slot while the other is still open stays in the cycle",
            buyA, sellA);

        int sellB = ledger.recordFillGuarded(RSN, ITEM, 1, false, 5, 5, true).roundTripId;
        assertEquals("only the final zero-cross closes it — still the same round trip",
            buyA, sellB);

        int next = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("the fully liquidated position opens the next cycle", sellB, next);
    }

    @Test
    public void identicalFillInASubsequentCycle_isNotFalselySuppressed()
    {
        ledger.recordFillGuarded(RSN, ITEM, 0, true, 10, 10, true);
        int firstSell = ledger.recordFillGuarded(RSN, ITEM, 0, false, 10, 10, true).roundTripId;

        // A genuine new position reusing the same slot and quantity builds held again: completing the
        // first lot reset slot 0's baselines, so the new cycle's fills are absorbed from zero —
        // suppression only ever catches a re-delivery of an already-absorbed cumulative within an
        // open offer.
        int secondBuy = ledger.recordFillGuarded(RSN, ITEM, 0, true, 10, 10, true).roundTripId;
        assertNotEquals("the new cycle is distinct from the closed one", firstSell, secondBuy);

        int secondSell = ledger.recordFillGuarded(RSN, ITEM, 0, false, 10, 10, true).roundTripId;
        assertEquals("the genuine repeat sell is applied within its own cycle",
            secondBuy, secondSell);

        int third = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("the genuine repeat still closes its cycle normally", secondSell, third);
    }

    @Test
    public void closingOneSlotDoesNotWipeAStillFillingSiblingSlot()
    {
        // Same item in two slots: slot 0 buys 100 (offer complete), slot 1 buys 100 but is STILL
        // FILLING (offer not complete), so slot 1's baseline must be retained.
        ledger.recordFillGuarded(RSN, ITEM, 0, true, 100, 100, true);
        ledger.recordFillGuarded(RSN, ITEM, 1, true, 100, 100, false);

        // A 200-unit sell on slot 0 liquidates the position: held hits zero and the cycle closes while
        // slot 1's buy is still open. Resetting every slot on close (rather than only completed offers'
        // slots) would wipe slot 1's baseline, so its next fill would re-count its whole cumulative.
        ledger.recordFillGuarded(RSN, ITEM, 0, false, 200, 200, true);

        // slot 1's buy fills 50 more (cumulative 100 -> 150): only 50 new units should enter held.
        ledger.recordFillGuarded(RSN, ITEM, 1, true, 50, 150, true);

        // If the sibling baseline survived, held is exactly 50, so selling 50 closes the next cycle.
        // If it was wiped, held would be 150 and this sell would leave 100 open — no close.
        int sellRt = ledger.recordFillGuarded(RSN, ITEM, 1, false, 50, 50, true).roundTripId;
        int after = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("a still-filling sibling slot keeps its baseline through another slot's close",
            sellRt, after);
    }

    @Test
    public void relogDoesNotDoubleCountAnOpenBuy()
    {
        // Session 1: a still-open buy fills to cumulative 1324 on slot 4 — held becomes 1324. Not
        // complete, so its baseline is retained for the re-feed to match against.
        ledger.recordFillGuarded(RSN, ITEM, 4, true, 1324, 1324, false);

        // Persist + restart (relog / rebuild): held, cycle, and per-slot absorbed cumulative restore.
        Map<Integer, RoundTripLedger.Entry> exported = ledger.export(RSN);
        RoundTripLedger restarted = new RoundTripLedger();
        restarted.importState(RSN, exported);

        // Login reconciliation re-feeds the still-open offer's full current cumulative, because the
        // rebuilt OfferStore has no baseline yet and the GE signal looks like a fresh 1324 fill. A
        // relog mints a fresh offer_id for the slot, so the guard must match on (slot, cumulative)
        // alone — never offer_id — or this is added on top of the restored held (the double-count).
        restarted.recordFillGuarded(RSN, ITEM, 4, true, 1324, 1324, false);

        // Proof the true held is still 1324, not 2648: selling exactly 1324 (completing) closes the cycle.
        int cycleBefore = restarted.peekRoundTripId(RSN, ITEM);
        restarted.recordFillGuarded(RSN, ITEM, 4, false, 1324, 1324, true);
        int cycleAfter = restarted.peekRoundTripId(RSN, ITEM);
        assertNotEquals("selling the true held must close the round trip — no relog double-count",
            cycleBefore, cycleAfter);
    }

    @Test
    public void differentItems_areTrackedIndependently()
    {
        int itemABuy = ledger.recordFill(RSN, ITEM, true, 5);
        int itemBBuy = ledger.recordFill(RSN, 1305, true, 5);
        assertEquals("a fresh item starts at the same initial cycle id as any other fresh item",
            itemABuy, itemBBuy);

        ledger.recordFill(RSN, ITEM, false, 5);
        int itemBStillOpen = ledger.recordFill(RSN, 1305, true, 1);
        assertEquals("liquidating item A must not roll item B's still-open cycle forward",
            itemBBuy, itemBStillOpen);
    }

    @Test
    public void nullOrEmptyRsn_returnsNullAndDoesNotThrow()
    {
        assertNull(ledger.recordFill(null, ITEM, true, 5));
        assertNull(ledger.recordFill("", ITEM, true, 5));
        assertNull(ledger.peekRoundTripId(null, ITEM));
    }

    @Test
    public void peekRoundTripId_doesNotMutateHeldQuantityOrCycle()
    {
        int buy = ledger.recordFill(RSN, ITEM, true, 5);
        Integer peeked = ledger.peekRoundTripId(RSN, ITEM);
        assertEquals(Integer.valueOf(buy), peeked);

        // Peeking repeatedly must never itself close the cycle.
        ledger.peekRoundTripId(RSN, ITEM);
        ledger.peekRoundTripId(RSN, ITEM);
        int sell = ledger.recordFill(RSN, ITEM, false, 5);
        assertEquals("cycle unaffected by peeks", buy, sell);
    }

    @Test
    public void relogMidCycle_importedStatePreservesTheOpenId()
    {
        int buy = ledger.recordFill(RSN, ITEM, true, 7);

        // Simulate a plugin restart: persist the entry, build a fresh ledger, restore it.
        Map<Integer, RoundTripLedger.Entry> exported = ledger.export(RSN);
        assertFalse(exported.isEmpty());

        RoundTripLedger restarted = new RoundTripLedger();
        restarted.importState(RSN, exported);

        int sellAfterRelog = restarted.recordFill(RSN, ITEM, false, 7);
        assertEquals("the id from before the relog is preserved on the imported ledger",
            buy, sellAfterRelog);

        int nextCycleBuy = restarted.recordFill(RSN, ITEM, true, 1);
        assertNotEquals("a new cycle still starts correctly after the restored one closes",
            sellAfterRelog, nextCycleBuy);
    }

    @Test
    public void importState_withNullOrEmptyRsnOrEntries_isNoOp()
    {
        ledger.importState(null, Collections.singletonMap(ITEM, new RoundTripLedger.Entry(5, 1)));
        ledger.importState(RSN, null);
        ledger.importState(RSN, Collections.emptyMap());
        assertTrue("no state materialized for RSN from any no-op import call", ledger.isEmpty(RSN));
    }

    @Test
    public void seedColdStart_onlyAppliesWhenNoStateExistsYet()
    {
        OfferRecord liveBuy = OfferRecord.newOffer(1L, 0, ITEM, "Abyssal whip", true, 50, 1_000, 1_000L)
            .withFill(30, 30_000L, OfferState.PARTIAL_FILL, 1_500L);

        ledger.seedColdStart(RSN, Collections.singletonList(liveBuy));
        assertFalse(ledger.isEmpty(RSN));

        // A sell of exactly the seeded quantity closes the cycle immediately — proving the
        // seed set heldQuantity to 30, not 0.
        int seededCycle = ledger.peekRoundTripId(RSN, ITEM);
        int sell = ledger.recordFill(RSN, ITEM, false, 30);
        assertEquals(seededCycle, sell);

        int afterSeededCycle = ledger.peekRoundTripId(RSN, ITEM);
        assertNotEquals("selling the seeded amount closed the seeded cycle", seededCycle, afterSeededCycle);
    }

    @Test
    public void seedColdStart_seedsBasisNotJustHeld()
    {
        // A seeded position must carry its cost basis, or currentBasis is null and breakeven falls
        // to the offer-records fallback that pools across already-sold lots (#1350).
        OfferRecord liveBuy = OfferRecord.newOffer(1L, 0, ITEM, "Abyssal whip", true, 50, 1_000, 1_000L)
            .withFill(30, 30_000L, OfferState.PARTIAL_FILL, 1_500L);

        ledger.seedColdStart(RSN, Collections.singletonList(liveBuy));

        assertEquals("seeded basis is the per-item average of the seed buys",
            Long.valueOf(1_000), ledger.currentBasis(RSN, ITEM, 0));
    }

    @Test
    public void seedColdStart_isNoOpWhenLedgerAlreadyHasState()
    {
        ledger.recordFill(RSN, ITEM, true, 5);
        Map<Integer, RoundTripLedger.Entry> before = ledger.export(RSN);

        OfferRecord liveBuy = OfferRecord.newOffer(1L, 0, ITEM, "Abyssal whip", true, 999, 1_000, 1_000L)
            .withFill(999, 999_000L, OfferState.PARTIAL_FILL, 1_500L);
        ledger.seedColdStart(RSN, Collections.singletonList(liveBuy));

        assertEquals("an already-populated ledger is never overwritten by cold-start seeding",
            before.get(ITEM).heldQuantity, ledger.export(RSN).get(ITEM).heldQuantity);
    }

    @Test
    public void seedColdStart_ignoresSellRecordsAndZeroFillBuys()
    {
        OfferRecord sellRecord = OfferRecord.newOffer(2L, 1, ITEM, "Abyssal whip", false, 10, 1_000, 1_000L)
            .withFill(10, 10_000L, OfferState.FILLED, 1_500L);
        OfferRecord zeroFillBuy = OfferRecord.newOffer(3L, 2, 1305, "Dragon longsword", true, 10, 1_000, 1_000L);

        ledger.seedColdStart(RSN, java.util.Arrays.asList(sellRecord, zeroFillBuy));
        assertTrue("neither a sell nor an unfilled buy contributes held quantity",
            ledger.isEmpty(RSN));
    }

    @Test
    public void capHeld_repairsADriftedPositionSoTheNextFlipGetsItsOwnId()
    {
        ledger.recordFill(RSN, ITEM, true, 40);
        ledger.recordBuyBasis(RSN, ITEM, 40, 900L);

        ledger.capHeld(RSN, java.util.Collections.emptyMap());

        assertEquals(0, ledger.heldQuantity(RSN, ITEM));
        assertEquals("the leftover cycle is closed, with its basis",
            null, ledger.currentBasis(RSN, ITEM, 0));
        int flip = ledger.recordFill(RSN, ITEM, true, 100);
        assertEquals(2, flip);
        ledger.recordFill(RSN, ITEM, false, 100);
        assertEquals(3, (int) ledger.peekRoundTripId(RSN, ITEM));
    }

    @Test
    public void capHeld_lowersToWhatIsOwnedButNeverRaisesOrClosesAnOpenPosition()
    {
        ledger.recordFill(RSN, ITEM, true, 140);

        ledger.capHeld(RSN, java.util.Collections.singletonMap(ITEM, 100L));
        assertEquals(100, ledger.heldQuantity(RSN, ITEM));
        ledger.capHeld(RSN, java.util.Collections.singletonMap(ITEM, 5_000_000_000L));
        assertEquals(100, ledger.heldQuantity(RSN, ITEM));
        assertEquals(1, (int) ledger.peekRoundTripId(RSN, ITEM));
    }

    @Test
    public void capHeld_doesNotAdvanceAPositionAlreadyClosed()
    {
        ledger.recordFill(RSN, ITEM, true, 10);
        ledger.recordFill(RSN, ITEM, false, 10);
        ledger.capHeld(RSN, java.util.Collections.emptyMap());
        ledger.capHeld(RSN, java.util.Collections.emptyMap());
        assertEquals(2, (int) ledger.peekRoundTripId(RSN, ITEM));
    }
}
