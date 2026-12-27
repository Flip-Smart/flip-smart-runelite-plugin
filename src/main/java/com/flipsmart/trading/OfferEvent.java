package com.flipsmart.trading;

import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferTransition;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;

@AllArgsConstructor(access = AccessLevel.PACKAGE)
public final class OfferEvent
{
    public final OfferTransition.Kind kind;
    public final OfferRecord record;
    public final int newlyFilledQuantity;
    public final long newlySpent;
    /** Generation of the slot when this delta was measured. Carried on the event
     *  rather than looked up by listeners because a terminal offer advances its
     *  slot's generation before they run, which would stamp an order's last fill
     *  with its successor's identity. */
    public final int slotGeneration;
    /** Slot the signal came from. A finished record no longer carries one. */
    public final int slot;
    /** This order took over from one for the same item whose ending was never seen. */
    public final boolean replaces;

    public OfferEvent(OfferTransition.Kind kind, OfferRecord record, int newlyFilledQuantity, long newlySpent,
        int slotGeneration, int slot)
    {
        this(kind, record, newlyFilledQuantity, newlySpent, slotGeneration, slot, false);
    }
}
