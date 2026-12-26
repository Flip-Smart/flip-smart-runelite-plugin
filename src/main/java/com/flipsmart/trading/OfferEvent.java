package com.flipsmart.trading;

import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferTransition;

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

    OfferEvent(OfferTransition.Kind kind, OfferRecord record, int newlyFilledQuantity, long newlySpent,
        int slotGeneration, int slot, boolean replaces)
    {
        this.kind = kind;
        this.record = record;
        this.newlyFilledQuantity = newlyFilledQuantity;
        this.newlySpent = newlySpent;
        this.slotGeneration = slotGeneration;
        this.slot = slot;
        this.replaces = replaces;
    }
}
