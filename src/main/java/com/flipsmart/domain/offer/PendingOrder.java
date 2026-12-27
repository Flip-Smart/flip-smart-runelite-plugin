package com.flipsmart.domain.offer;

import lombok.RequiredArgsConstructor;

/**
 * Represents a pending buy order in a GE slot.
 */
@RequiredArgsConstructor
public class PendingOrder
{
	public final int itemId;
	public final String itemName;
	public final int quantity;        // Total quantity ordered
	public final int quantityFilled;  // How many have been filled so far
	public final long pricePerItem;
	public final Long recommendedSellPrice;
	public final int slot;
}
