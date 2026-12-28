package com.flipsmart.trading;

import com.flipsmart.FlipSmartApiClient;
import com.flipsmart.PlayerSession;
import com.flipsmart.api.dto.Dtos.TransactionRequest;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.domain.offer.OfferTransition;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;

/**
 * Single recording point for GE transactions, driven by OfferEvents from OfferStore.
 * Generates a deterministic per-event idempotency key and delegates to the API client.
 * The backend partial-unique index is the durable backstop; this class adds a
 * bounded client-side guard to suppress immediate duplicate sends within one session.
 */
@Singleton
@RequiredArgsConstructor
public final class TransactionLogger
{
    public enum Type { PLACE, FILL }

    private static final int SEEN_KEYS_CAPACITY = 512;

    private final FlipSmartApiClient apiClient;
    private final PlayerSession session;
    private final Supplier<Optional<String>> rsnSupplier;
    private final RoundTripLedger roundTripLedger;

    // Fired after a sell fill's push resolves (the backend pairs the flip within that
    // request), so session P&L can refresh off the just-recorded completed flip rather
    // than waiting for the next timer poll.
    private volatile Runnable onSellRecorded;

    // Tags recorded transactions with the player's active flip timeframe; defaults to untagged.
    private volatile Supplier<String> timeframeSupplier = () -> null;

    private final Set<String> seenKeys = Collections.synchronizedSet(
        Collections.newSetFromMap(
            new LinkedHashMap<String, Boolean>()
            {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest)
                {
                    return size() > SEEN_KEYS_CAPACITY;
                }
            }));

    @Inject
    public TransactionLogger(FlipSmartApiClient apiClient, PlayerSession session, RoundTripLedger roundTripLedger)
    {
        this(apiClient, session, session::getRsnSafe, roundTripLedger);
    }

    public void setOnSellRecorded(Runnable callback)
    {
        this.onSellRecorded = callback;
    }

    public void setTimeframeSupplier(Supplier<String> supplier)
    {
        this.timeframeSupplier = supplier;
    }

    public void onOfferEvent(OfferEvent e)
    {
        if (e.replaces)
        {
            roundTripLedger.finishSlot(rsnSupplier.get().orElse(null), e.record.getItemId(), e.slot, e.record.isBuy());
        }
        switch (e.kind)
        {
            case PLACED:
                // An offer first seen already filling (immediate / offline fill) records the
                // fill only — never a separate qty-0 placement row. The placement row is for
                // genuine 0-filled placements; emitting both here would double-log the order
                // versus the single fill the old recording path produced.
                if (e.newlyFilledQuantity > 0)
                {
                    recordFill(e.record, e.newlyFilledQuantity, e.newlySpent, e.slotGeneration);
                }
                else
                {
                    recordPlacement(e.record, e.slotGeneration);
                }
                break;
            case FILLED_DELTA:
            case COMPLETED:
            case CANCELLED:
                if (e.newlyFilledQuantity > 0)
                {
                    recordFill(e.record, e.newlyFilledQuantity, e.newlySpent, e.slotGeneration);
                }
                break;
            default:
                // COLLECTED, NONE, REJECTED — nothing to record
                break;
        }
        // After recording, so an ending that did carry fills has already been measured.
        if (e.kind == OfferTransition.Kind.CANCELLED || e.kind == OfferTransition.Kind.COLLECTED)
        {
            roundTripLedger.finishSlot(rsnSupplier.get().orElse(null), e.record.getItemId(), e.slot, e.record.isBuy());
        }
    }

    /** A dismissed sell belongs to the cycle that dismissal closed, not the current one. */
    private Integer roundTripIdFor(String rsn, OfferRecord r)
    {
        int dismissed = r.isDismissedSell() ? roundTripLedger.dismissedCycle(rsn, r.getItemId()) : 0;
        return dismissed > 0 ? Integer.valueOf(dismissed) : roundTripLedger.peekRoundTripId(rsn, r.getItemId());
    }

    private void recordPlacement(OfferRecord r, int slotGeneration)
    {
        String rsn = rsnSupplier.get().orElse(null);
        String key = idempotencyKey(rsn, r, Type.PLACE);
        // Zero-fill placement: peek the current cycle rather than recordFill, since no
        // quantity actually moved and peeking must never trip a zero-crossing.
        Integer roundTripId = roundTripIdFor(rsn, r);
        if (alreadySent(key, normalizedDedupKey(rsn, roundTripId, r, Type.PLACE, slotGeneration)))
        {
            return;
        }
        apiClient.recordTransactionAsync(baseBuilder(r, 0, r.getPrice(), rsn, key).roundTripId(roundTripId).slotGeneration(slotGeneration).build());
    }

    private void recordFill(OfferRecord r, int newlyFilled, long newlySpent, int slotGeneration)
    {
        String rsn = rsnSupplier.get().orElse(null);
        String key = idempotencyKey(rsn, r, Type.FILL);
        // Peek (non-mutating) the round trip this fill belongs to for the dedup key
        // BEFORE the guard, so a suppressed duplicate never advances the ledger.
        Integer roundTripId = roundTripIdFor(rsn, r);
        if (alreadySent(key, normalizedDedupKey(rsn, roundTripId, r, Type.FILL, slotGeneration)))
        {
            return;
        }
        // Rounded rather than truncated: this now also feeds recordBuyBasis below, and truncation
        // biased every weighted-average basis down by up to 1gp/item.
        long pricePerItem = newlyFilled > 0 ? Math.round((double) newlySpent / newlyFilled) : 0;
        // The offer is done filling (so its slot's cumulative baseline may reset) once it is no longer
        // NEW or PARTIAL_FILL — i.e. FILLED, collected, or cancelled. A still-filling offer keeps its
        // baseline so a sibling slot of the same item is never double-counted on a mid-fill close.
        OfferState state = r.getState();
        boolean offerComplete = state != OfferState.NEW
            && state != OfferState.PARTIAL_FILL;
        RoundTripLedger.FillResult fill = r.isDismissedSell()
            ? new RoundTripLedger.FillResult(roundTripId, false, newlyFilled)
            : roundTripLedger.recordFillGuarded(
            rsn, r.getItemId(), r.getSlot(), r.isBuy(), newlyFilled, r.getFilledQuantity(), offerComplete);
        if (fill.duplicateSuppressed)
        {
            // A duplicate/phantom closing fill (Collect re-detection under a churned offer_id) that
            // the peek-based dedup above can't catch: the genuine close already advanced the cycle,
            // so this fill's peeked id — and thus its dedup key — differs from the original's. The
            // ledger recognised it as a byte-identical re-delivery and mutated nothing; forwarding
            // it would stamp the backend with the next cycle's id, so drop it here.
            // Basis is deliberately not folded either — a re-delivery buys nothing.
            return;
        }
        if (r.isBuy())
        {
            // Folded quantity, not the caller's: the ledger rebaselines a slot-keyed fill against
            // what that slot already absorbed, and the basis has to describe the same items.
            roundTripLedger.recordBuyBasis(rsn, r.getItemId(), fill.foldedQuantity, pricePerItem);
        }
        java.util.concurrent.CompletableFuture<Void> sent = apiClient.recordTransactionAsync(
            baseBuilder(r, newlyFilled, pricePerItem, rsn, key).roundTripId(fill.roundTripId).slotGeneration(slotGeneration).build());
        if (!r.isBuy() && onSellRecorded != null)
        {
            sent.thenRun(onSellRecorded);
        }
    }

    /**
     * True if either the exact per-record key or the churn-resistant normalized key
     * has already been sent this session; records both so a later re-report — under
     * the same record OR a Collect-re-detected new offerId — is suppressed. Purely
     * additive: anything not matched is sent exactly as before.
     */
    private boolean alreadySent(String key, String normalizedKey)
    {
        synchronized (seenKeys)
        {
            boolean seen = seenKeys.contains(key) || seenKeys.contains(normalizedKey);
            seenKeys.add(key);
            seenKeys.add(normalizedKey);
            return seen;
        }
    }

    /**
     * Identity of a logical fill/placement that survives Collect-driven offer_id and
     * timestamp churn: {@code rsn:itemId:isBuy:slot:roundTrip:TYPE:cumulative:generation}.
     * The slot generation tells a re-report from the next offer in that slot, which can reach
     * the same cumulative within one round trip. The GE
     * slot is included because {@code filledQuantity} is per-offer, so two CONCURRENT
     * same-item offers (different slots) can reach the same cumulative — without the
     * slot they would collide and the second fill would be dropped. A real re-report
     * keeps its slot even when its offer_id churns, so suppression still works. Used
     * only for client-side send suppression; the sent idempotency key is unchanged.
     */
    static String normalizedDedupKey(String rsn, Integer roundTripId,
                                     OfferRecord r, Type type, int slotGeneration)
    {
        long cumulative = type == Type.PLACE ? 0 : r.getFilledQuantity();
        return rsn + ":" + r.getItemId() + ":" + r.isBuy() + ":" + r.getSlot()
            + ":" + roundTripId + ":" + type + ":" + cumulative + ":" + slotGeneration;
    }

    private TransactionRequest.Builder baseBuilder(OfferRecord r,
                                                    int qty, long price, String rsn, String key)
    {
        Long recPrice = r.isBuy() ? session.getRecommendedPrice(r.getItemId()) : null;
        return TransactionRequest
            .builder(r.getItemId(), r.getItemName(), r.isBuy(), qty, price)
            .geSlot(r.getSlot())
            .recommendedSellPrice(recPrice)
            .rsn(rsn)
            .totalQuantity(r.getTotalQuantity())
            .idempotencyKey(key)
            .offerId(r.getOfferId())
            .timeframe(timeframeSupplier.get());
    }

    /**
     * Deterministic idempotency key for a single logical record+type combination.
     * Format: {@code rsn:offerId:createdAtMillis:TYPE:cumulative}
     * where cumulative=0 for PLACE, filledQuantity for FILL.
     */
    public static String idempotencyKey(String rsn, OfferRecord r, Type type)
    {
        long cumulative = type == Type.PLACE ? 0 : r.getFilledQuantity();
        return rsn + ":" + r.getOfferId() + ":" + r.getCreatedAtMillis() + ":" + type + ":" + cumulative;
    }

    /**
     * Emit the live FILL an offline-completed sell never sent — its GE slot was gone at
     * login, so it bypassed {@link #onOfferEvent}. Fired once per record by offline sync
     * (the ledger fill is recorded there); the deterministic key lets the backend floor a
     * later History backfill for the same offer, so the two never double-count.
     */
    public void recordOfflineSellFill(OfferRecord r)
    {
        if (r.isBuy() || r.getFilledQuantity() <= 0)
        {
            return;
        }
        String rsn = rsnSupplier.get().orElse(null);
        int qty = r.getFilledQuantity();
        long pricePerItem = Math.round((double) r.getSpent() / qty);
        Integer roundTripId = roundTripIdFor(rsn, r);
        apiClient.recordTransactionAsync(
            baseBuilder(r, qty, pricePerItem, rsn, idempotencyKey(rsn, r, Type.FILL))
                .roundTripId(roundTripId).build());
    }
}
