package com.flipsmart.domain.flip;

import lombok.RequiredArgsConstructor;

/** A lot bought and held in inventory, awaiting a sell listing. */
@RequiredArgsConstructor
public final class AwaitingSaleLot
{
    public final int itemId;
    public final String itemName;
    public final int quantity;
    public final long avgBuyPrice;
    public final long totalInvested;
    /** ISO-8601 time of the buy this lot came from; null when unknown (time-scopes realized P&L). */
    public final String firstBuyTime;
}
