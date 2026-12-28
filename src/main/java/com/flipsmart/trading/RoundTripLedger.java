package com.flipsmart.trading;

import com.flipsmart.domain.offer.OfferRecord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;

/**
 * Zero-crossing round-trip id ledger, keyed by (rsn, itemId).
 *
 * Tracks the running held quantity the plugin has observed (buys minus sells) and
 * assigns a monotonic id to every fill between two zero-crossings, so the backend can
 * match a sell to buys strictly within one round trip instead of across unrelated
 * same-item positions. A full or over liquidation (held quantity returns to zero or
 * below) closes the current cycle; whatever follows starts a new one.
 *
 * The cycle id is deliberately item-scoped (not slot-scoped) so a round trip that spans
 * several GE slots still matches. Slot is used only as a guard: a duplicate/phantom fill
 * that repeats the exact fill which just closed a cycle is ignored so it cannot prematurely
 * advance the cycle and poison the round-trip id of every later real fill.
 */
@Singleton
public final class RoundTripLedger
{
    private static final int INITIAL_CYCLE_ID = 1;
    private static final int MAX_RECENT_LOTS = 64;

    /** Per-(rsn, itemId) state: quantity currently held, the active cycle id, and the cumulative
     *  already absorbed for the current offer on each GE slot. */
    public static final class Entry
    {
        public int heldQuantity;
        public int cycleId;

        /**
         * Buy-side quantity and outlay accumulated for the CURRENT cycle, zeroed when it closes.
         * Scoping them to the cycle is what keeps a cost basis from averaging across positions the
         * player has already fully liquidated.
         */
        public int boughtQuantity;
        public long boughtSpent;

        /**
         * The cycle's most recent buys as {quantity, pricePerItem}, oldest first and bounded; older
         * buys survive only in the totals above. Lets a sell be priced by the stock it most likely
         * is, rather than by a stale lot that left without a tracked sell and kept the cycle open.
         */
        public List<long[]> recentLots;

        /**
         * Cumulative filled quantity already folded into {@code heldQuantity} for the offer currently
         * on each (slot, direction), keyed by {@code slot * 2 + (isBuy ? 1 : 0)}. PERSISTED: on relog
         * the login reconciliation re-feeds an open offer's full current cumulative, and matching it
         * against the persisted absorbed cumulative lets the ledger recognise it as already-absorbed
         * and apply a zero delta instead of double-counting. Deliberately offer-id-AGNOSTIC — a relog
         * mints a fresh offer_id for the same slot, so keying on offer_id would miss the re-feed.
         * Direction is part of the key because a buy and a sell reuse the same slot with independent
         * cumulatives. A slot's entry is reset when that slot's own offer completes (not on cycle
         * close), so a still-filling sibling slot keeps its baseline. A finished offer leaves its total
         * negated: no baseline for the next offer, but proof to {@link #recordOfflineSell} that it was
         * counted. Lazily created so old persisted blobs deserialize.
         */
        public Map<Integer, Integer> absorbedBySlotDir;

        /**
         * Fingerprint (slot:isBuy:cumulative) of the fill that most recently closed a cycle, or null
         * when the current position is open. Session-local ({@code transient}): it catches a
         * re-delivery of the closing fill even after that slot's {@link #absorbedBySlotDir} baseline
         * was reset on offer completion — a Collect re-detect. Direction keeps a genuine new lot, which
         * opens the next cycle in the opposite direction, from being falsely suppressed.
         */
        public transient String lastClosingFingerprint;

        /** The cycle the player last dismissed, or 0. Units held outside {@code heldQuantity} are theirs to keep. */
        public int dismissedCycle;

        public Entry()
        {
        }

        public Entry(int heldQuantity, int cycleId)
        {
            this.heldQuantity = heldQuantity;
            this.cycleId = cycleId;
        }
    }

    /** Outcome of a guarded fill: the round-trip id, and whether the fill was a suppressed
     *  duplicate the caller should not forward. */
    @RequiredArgsConstructor
    public static final class FillResult
    {
        public final Integer roundTripId;
        public final boolean duplicateSuppressed;

        /**
         * Quantity actually folded into held, which is not always what the caller passed — a
         * slot-keyed fill rebaselines against what that slot has already absorbed. Cost basis
         * must follow this number, or the money would describe a different number of items.
         */
        public final int foldedQuantity;
    }

    private final Object lock = new Object();
    private final Map<String, Map<Integer, Entry>> byRsn = new HashMap<>();

    /**
     * Slot-unaware overload retained for round-trip accounting that has no GE slot to key on
     * (and for tests exercising pure zero-crossing semantics). Applies no duplicate-fill guard.
     */
    public Integer recordFill(String rsn, int itemId, boolean isBuy, int deltaQuantity)
    {
        return recordFillGuarded(rsn, itemId, null, isBuy, deltaQuantity, 0, false).roundTripId;
    }

    /**
     * Apply a fill for (rsn, itemId). Returns the round-trip id it belongs to, and whether the fill was
     * recognised as an already-absorbed re-delivery and suppressed. The id is {@code null} when
     * {@code rsn} can't be resolved — the caller sends no id in that case rather than guess.
     *
     * <p>The cycle id stays item-scoped so the backend can still match a sell to buys of the same item
     * across whichever GE slots the round trip happened to use.
     *
     * <p>For a slot-keyed fill the delta folded into {@code heldQuantity} is derived from the offer's
     * {@code cumulativeQuantity} against the cumulative already absorbed for that {@code (slot,
     * direction)} — NOT from the caller's {@code deltaQuantity}. This makes held idempotent to a
     * re-fed cumulative: on relog the login reconciliation re-feeds an open offer's full current
     * cumulative (the rebuilt OfferStore has no baseline, so the GE signal looks like one big fresh
     * fill), and without this the ledger would add it on top of the already-restored held, permanently
     * biasing held so it never returns to zero, freezing the round-trip cycle and consolidating
     * unrelated same-item positions. A cumulative equal to what's already absorbed is a re-feed and is
     * suppressed; a lower cumulative is a fresh offer reusing the slot and rebaselines to it.
     *
     * <p>Passing a null {@code slot} keeps the legacy delta-based path (no cumulative tracking) for
     * round-trip accounting that has no GE slot to key on and for tests exercising pure zero-crossing.
     */
    public FillResult recordFillGuarded(String rsn, int itemId, Integer slot, boolean isBuy,
                                        int deltaQuantity, int cumulativeQuantity, boolean offerComplete)
    {
        synchronized (lock)
        {
            if (rsn == null || rsn.isEmpty())
            {
                return new FillResult(null, false, 0);
            }
            Entry e = entryFor(rsn, itemId);

            // Guard for a re-delivery of the fill that just CLOSED the cycle after the absorbed map was
            // cleared on close — a Collect re-detect. Direction keeps a genuine opposite-side new lot
            // from being suppressed.
            String fingerprint = slot == null ? null : slot + ":" + isBuy + ":" + cumulativeQuantity;
            if (fingerprint != null && fingerprint.equals(e.lastClosingFingerprint))
            {
                return new FillResult(e.cycleId, true, 0);
            }

            int effectiveDelta;
            if (slot == null)
            {
                effectiveDelta = deltaQuantity;
            }
            else
            {
                if (e.absorbedBySlotDir == null)
                {
                    e.absorbedBySlotDir = new HashMap<>();
                }
                int key = slotKey(slot, isBuy);
                int absorbed = Math.max(0, e.absorbedBySlotDir.getOrDefault(key, 0));
                if (cumulativeQuantity == absorbed)
                {
                    // Exactly the cumulative already folded in for this (slot, direction): a relog
                    // re-feed or a duplicate re-delivery. Fold nothing; tell the caller not to forward.
                    return new FillResult(e.cycleId, true, 0);
                }
                // A lower cumulative means a fresh offer reused the slot (fills restart at 0), so its
                // whole cumulative is new; a higher one is genuine incremental progress on this offer.
                effectiveDelta = cumulativeQuantity > absorbed ? cumulativeQuantity - absorbed : cumulativeQuantity;
                e.absorbedBySlotDir.put(key, cumulativeQuantity);
            }

            int heldBefore = e.heldQuantity;
            e.heldQuantity = Math.max(0, heldBefore + (isBuy ? effectiveDelta : -effectiveDelta));
            int roundTripId = e.cycleId;
            // Advance the cycle only on a genuine positive->zero crossing. If held was already zero — a
            // fully-liquidated position still receiving sell fills (overselling externally-sourced stock,
            // or a ledger drifted low) — don't re-close on every fill and run the cycle away.
            boolean closed = heldBefore > 0 && e.heldQuantity == 0;
            if (closed)
            {
                closeCycle(e);
            }
            e.lastClosingFingerprint = closed ? fingerprint : null;
            // Reset THIS slot's baselines once its own offer is done filling (COMPLETED / CANCELLED),
            // so the next offer reusing the slot rebaselines from zero even at a coincidentally-equal
            // cumulative. Sibling slots are deliberately left intact: a same-item offer still filling in
            // another slot must keep its baseline, or its next fill would re-count its whole cumulative
            // instead of just the increment when held momentarily crosses zero. Resetting on offer
            // completion rather than on cycle close is what distinguishes a finished slot from a
            // still-open sibling — the ledger has no per-slot open/closed view otherwise.
            if (offerComplete && slot != null)
            {
                finish(e, slot, true);
                finish(e, slot, false);
            }
            return new FillResult(roundTripId, false, effectiveDelta);
        }
    }

    /**
     * Forget the baselines of offers no longer in a slot. {@link #recordFillGuarded} resets a slot only
     * when an offer's last fill completes it, so an offer that ended without one (cancelled or collected
     * part-filled) would have the next offer in that slot under-counted, leaving held above zero for good.
     */
    public void retainBaselines(String rsn, List<OfferRecord> liveOffers)
    {
        synchronized (lock)
        {
            byRsn.getOrDefault(rsn, Collections.emptyMap()).forEach((itemId, e) ->
            {
                if (e.absorbedBySlotDir != null)
                {
                    e.absorbedBySlotDir.keySet().removeIf(key -> liveOffers.stream().noneMatch(r ->
                        r.getItemId() == itemId && r.getSlot() != null && slotKey(r.getSlot(), r.isBuy()) == key));
                }
            });
        }
    }

    /**
     * Fold in a sell whose slot was gone at login, less whatever was already counted as it filled.
     * A null slot means the offer was displaced while being watched, so it was counted already.
     */
    public void recordOfflineSell(String rsn, int itemId, Integer slot, int filledQuantity)
    {
        synchronized (lock)
        {
            if (rsn == null || slot == null)
            {
                return;
            }
            Map<Integer, Integer> absorbed = entryFor(rsn, itemId).absorbedBySlotDir;
            int counted = absorbed == null ? 0 : Math.abs(absorbed.getOrDefault(slotKey(slot, false), 0));
            if (filledQuantity > counted)
            {
                recordFill(rsn, itemId, false, filledQuantity - counted);
            }
        }
    }

    /**
     * An offer was cancelled or collected. Negates its total rather than dropping it: the next offer in
     * the slot starts from zero, while {@link #recordOfflineSell} can still tell it was counted.
     */
    public void finishSlot(String rsn, int itemId, int slot, boolean isBuy)
    {
        synchronized (lock)
        {
            Entry e = byRsn.getOrDefault(rsn, Collections.emptyMap()).get(itemId);
            if (e != null && e.absorbedBySlotDir != null)
            {
                finish(e, slot, isBuy);
            }
        }
    }

    private static void finish(Entry e, int slot, boolean isBuy)
    {
        e.absorbedBySlotDir.computeIfPresent(slotKey(slot, isBuy), (key, total) -> -Math.abs(total));
    }

    /** The position is gone, so its cost basis goes with it: the next cycle must not inherit it. */
    private static void closeCycle(Entry e)
    {
        e.cycleId++;
        e.boughtQuantity = 0;
        e.boughtSpent = 0L;
        e.recentLots = null;
    }

    /**
     * Lower each held quantity to what the player owns, closing the cycle where that is nothing. Repairs
     * a held left too high by sales this client never saw. Never raises one: owned stock need not be a flip.
     */
    public void capHeld(String rsn, Map<Integer, Long> owned)
    {
        synchronized (lock)
        {
            byRsn.getOrDefault(rsn, Collections.emptyMap()).forEach((itemId, e) ->
            {
                long have = owned.getOrDefault(itemId, 0L);
                if (have == 0)
                {
                    e.dismissedCycle = 0; // nothing kept is left
                }
                if (e.heldQuantity > have)
                {
                    e.heldQuantity = (int) have;
                    if (have == 0)
                    {
                        closeCycle(e);
                    }
                }
            });
        }
    }

    /** The player dismissed the position: close its cycle so the next buy starts a new one. */
    public void forget(String rsn, int itemId)
    {
        synchronized (lock)
        {
            if (rsn != null && !rsn.isEmpty())
            {
                Entry e = entryFor(rsn, itemId);
                e.heldQuantity = 0;
                e.dismissedCycle = e.cycleId;
                closeCycle(e);
            }
        }
    }

    /** The cycle of {@code itemId} the player last dismissed, or 0 if they never have. */
    public int dismissedCycle(String rsn, int itemId)
    {
        synchronized (lock)
        {
            Entry e = byRsn.getOrDefault(rsn, Collections.emptyMap()).get(itemId);
            return e == null ? 0 : e.dismissedCycle;
        }
    }

    /** The player dismissed their position in {@code itemId} and holds none bought since. */
    public boolean isDismissed(String rsn, int itemId)
    {
        return dismissedCycle(rsn, itemId) > 0 && heldQuantity(rsn, itemId) == 0;
    }

    private static int slotKey(int slot, boolean isBuy)
    {
        return slot * 2 + (isBuy ? 1 : 0);
    }

    /**
     * Fold a buy's quantity and outlay into the current cycle's cost basis.
     *
     * <p>Takes a per-item price rather than a total so the money always corresponds to the
     * quantity actually folded in: {@link #recordFillGuarded} may rebaseline a fill's quantity
     * against what a slot has already absorbed, and a separately-supplied total would then
     * describe a different number of items than the one recorded.</p>
     *
     * <p>A non-positive price contributes nothing — a placement row carries no price, and folding
     * it in would drag the average toward zero.</p>
     */
    public void recordBuyBasis(String rsn, int itemId, int quantity, long pricePerItem)
    {
        if (rsn == null || rsn.isEmpty() || quantity <= 0 || pricePerItem <= 0)
        {
            return;
        }
        synchronized (lock)
        {
            Entry e = entryFor(rsn, itemId);
            e.boughtQuantity += quantity;
            e.boughtSpent += quantity * pricePerItem;
            List<long[]> lots = e.recentLots = e.recentLots == null ? new ArrayList<>() : e.recentLots;
            int n = lots.size();
            if (n > 0 && lots.get(n - 1)[1] == pricePerItem)
            {
                lots.set(n - 1, new long[]{lots.get(n - 1)[0] + quantity, pricePerItem});
            }
            else if (lots.add(new long[]{quantity, pricePerItem}) && n == MAX_RECENT_LOTS)
            {
                lots.remove(0);
            }
        }
    }

    /**
     * Quantity the player is currently observed to hold for (rsn, itemId). Zero when the position
     * is closed or unknown. Lets callers ask whether anything still depends on an item's history.
     */
    public int heldQuantity(String rsn, int itemId)
    {
        if (rsn == null || rsn.isEmpty())
        {
            return 0;
        }
        synchronized (lock)
        {
            return entryFor(rsn, itemId).heldQuantity;
        }
    }

    /**
     * Average buy price of the {@code quantity} most recent units bought in the OPEN cycle (the whole
     * cycle when non-positive or larger), or {@code null} when it has taken no priced buys. Because a
     * closed cycle's basis is cleared, this can never average across a position already liquidated.
     */
    public Long currentBasis(String rsn, int itemId, int quantity)
    {
        if (rsn == null || rsn.isEmpty())
        {
            return null;
        }
        synchronized (lock)
        {
            Entry e = entryFor(rsn, itemId);
            if (e.boughtQuantity <= 0)
            {
                return null;
            }
            long want = quantity > 0 ? Math.min(quantity, e.boughtQuantity) : e.boughtQuantity;
            long left = want;
            long olderQty = e.boughtQuantity;
            double spent = 0;
            double olderSpent = e.boughtSpent;
            List<long[]> lots = e.recentLots == null ? Collections.emptyList() : e.recentLots;
            for (int i = lots.size() - 1; i >= 0 && left > 0; i--)
            {
                long[] lot = lots.get(i);
                spent += (double) Math.min(lot[0], left) * lot[1];
                left -= lot[0];
                olderQty -= lot[0];
                olderSpent -= (double) lot[0] * lot[1];
            }
            // Buys older than the retained lots are priced from what the totals hold beyond them.
            return Math.round((left > 0 ? spent + left * olderSpent / olderQty : spent) / want);
        }
    }

    /**
     * The current round-trip id for (rsn, itemId) without mutating held quantity. Used to
     * stamp zero-fill placement rows so they carry the same id their eventual fills will.
     */
    public Integer peekRoundTripId(String rsn, int itemId)
    {
        synchronized (lock)
        {
            if (rsn == null || rsn.isEmpty())
            {
                return null;
            }
            return entryFor(rsn, itemId).cycleId;
        }
    }

    private Entry entryFor(String rsn, int itemId)
    {
        return byRsn.computeIfAbsent(rsn, k -> new HashMap<>())
            .computeIfAbsent(itemId, k -> new Entry(0, INITIAL_CYCLE_ID));
    }

    /**
     * Snapshot of every itemId -> Entry tracked for {@code rsn}, for persistence. Entries are
     * deep-copied so a later mutation via {@link #recordFill} can't race with serialization of
     * this snapshot on another thread.
     */
    public Map<Integer, Entry> export(String rsn)
    {
        synchronized (lock)
        {
            Map<Integer, Entry> existing = byRsn.get(rsn);
            if (existing == null)
            {
                return Collections.emptyMap();
            }
            Map<Integer, Entry> copy = new HashMap<>();
            for (Map.Entry<Integer, Entry> entry : existing.entrySet())
            {
                Entry source = entry.getValue();
                Entry clone = new Entry(source.heldQuantity, source.cycleId);
                // The open cycle's basis travels with the position it describes; a restored
                // position without it falls back to averaging across already-closed flips.
                clone.boughtQuantity = source.boughtQuantity;
                clone.boughtSpent = source.boughtSpent;
                clone.dismissedCycle = source.dismissedCycle;
                // Lots are replaced, never mutated in place, so a shallow copy is a safe snapshot.
                clone.recentLots = source.recentLots == null ? null : new ArrayList<>(source.recentLots);
                if (source.absorbedBySlotDir != null)
                {
                    clone.absorbedBySlotDir = new HashMap<>(source.absorbedBySlotDir);
                }
                copy.put(entry.getKey(), clone);
            }
            return copy;
        }
    }

    public void clear()
    {
        synchronized (lock)
        {
            byRsn.clear();
        }
    }

    /** True when no state has ever been recorded for {@code rsn} (cold start / first run). */
    public boolean isEmpty(String rsn)
    {
        synchronized (lock)
        {
            return rsn == null || !byRsn.containsKey(rsn);
        }
    }

    /** Replace all state for {@code rsn} with {@code entries} (e.g. restored from persistence). */
    public void importState(String rsn, Map<Integer, Entry> entries)
    {
        synchronized (lock)
        {
            if (rsn == null || rsn.isEmpty() || entries == null || entries.isEmpty())
            {
                return;
            }
            byRsn.put(rsn, new HashMap<>(entries));
        }
    }

    /**
     * Conservative cold-start seed, applied only when {@code rsn} has no ledger state at
     * all — a genuine first run, e.g. this feature shipping to an account that already has
     * an open GE position. Seeds held quantity per item from currently-live unmatched buy
     * fills so the next sell of that pre-existing position doesn't collide with a fresh
     * cycle that has never seen it.
     */
    public void seedColdStart(String rsn, List<OfferRecord> liveUnmatchedBuys)
    {
        synchronized (lock)
        {
            if (rsn == null || rsn.isEmpty() || !isEmpty(rsn) || liveUnmatchedBuys == null || liveUnmatchedBuys.isEmpty())
            {
                return;
            }
            Map<Integer, Entry> seeded = seedMapFrom(liveUnmatchedBuys);
            if (!seeded.isEmpty())
            {
                byRsn.put(rsn, seeded);
            }
        }
    }

    private static Map<Integer, Entry> seedMapFrom(List<OfferRecord> liveUnmatchedBuys)
    {
        Map<Integer, Entry> seeded = new HashMap<>();
        for (OfferRecord r : liveUnmatchedBuys)
        {
            if (!r.isBuy() || r.getFilledQuantity() <= 0)
            {
                continue;
            }
            Entry e = seeded.computeIfAbsent(r.getItemId(), k -> new Entry(0, INITIAL_CYCLE_ID));
            e.heldQuantity += r.getFilledQuantity();
            // Seed the cost basis too, not just the quantity. A seeded position with no basis
            // leaves currentBasis null, which sends breakeven to the never-evicted offer-records
            // fallback that averages across already-sold lots.
            e.boughtQuantity += r.getFilledQuantity();
            e.boughtSpent += r.getSpent();
        }
        return seeded;
    }
}
