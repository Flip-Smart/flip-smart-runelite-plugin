package com.flipsmart;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Represents a single entry from the in-game GE History tab (interface 383).
 */
@Getter
@RequiredArgsConstructor
public class GEHistoryEntry
{
	private final int itemId;
	private final boolean isBuy;
	private final int quantity;
	private final long pricePerItem;

	@Override
	public String toString()
	{
		return String.format("GEHistoryEntry{%s itemId=%d, qty=%d, price=%d}",
			isBuy ? "BUY" : "SELL", itemId, quantity, pricePerItem);
	}
}
