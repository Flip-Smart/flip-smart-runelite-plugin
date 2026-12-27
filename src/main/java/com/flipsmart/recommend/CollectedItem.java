package com.flipsmart.recommend;

import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public final class CollectedItem {

    private final int itemId;
    private final CollectOrigin origin;
    private final boolean hasSellPrice;
    private final long detectedAtMillis;

    public int getItemId() { return itemId; }
    public CollectOrigin getOrigin() { return origin; }
    public boolean hasSellPrice() { return hasSellPrice; }
    public long getDetectedAtMillis() { return detectedAtMillis; }
}
