package com.flipsmart.domain.offer;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

/** Outcome of OfferStateMachine.decide(): the resulting record plus what observably happened. */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class OfferTransition
{
    public enum Kind { NONE, PLACED, FILLED_DELTA, COMPLETED, COLLECTED, CANCELLED, REJECTED }

    public final Kind kind;
    public final OfferRecord record;      // updated record (null only when REJECTED with no prior)
    public final int newlyFilledQuantity; // fill delta for this signal (also nonzero on PLACED with an immediate fill, and on CANCELLED carrying a residual fill)

    public static OfferTransition of(Kind kind, OfferRecord record, int newlyFilledQuantity)
    {
        return new OfferTransition(kind, record, newlyFilledQuantity);
    }

    public static OfferTransition rejected(OfferRecord unchanged)
    {
        return new OfferTransition(Kind.REJECTED, unchanged, 0);
    }
}
