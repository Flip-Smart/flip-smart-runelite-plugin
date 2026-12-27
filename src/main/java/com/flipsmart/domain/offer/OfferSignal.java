package com.flipsmart.domain.offer;

import lombok.RequiredArgsConstructor;
import net.runelite.api.GrandExchangeOfferState;

/** A GrandExchangeOfferChanged event reduced to the fields the state machine needs. */
@RequiredArgsConstructor
public final class OfferSignal
{
    public final int slot;
    public final GrandExchangeOfferState geState;
    public final int itemId;
    public final String itemName;
    public final int totalQuantity;
    public final long price;
    public final int quantitySold;   // cumulative, as reported by the client
    public final long spent;         // cumulative, as reported by the client

    public boolean isBuy()
    {
        return isBuyState(geState);
    }

    /** Whether a GE offer state is a buy-side state. */
    public static boolean isBuyState(GrandExchangeOfferState state)
    {
        return state == GrandExchangeOfferState.BUYING
            || state == GrandExchangeOfferState.BOUGHT
            || state == GrandExchangeOfferState.CANCELLED_BUY;
    }
}
