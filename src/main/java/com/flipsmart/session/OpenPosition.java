package com.flipsmart.session;

import lombok.RequiredArgsConstructor;

/**
 * An unsold position held during the session: the quantity still to be sold, plus the
 * basis and target used to value it. Deliberately not an {@code ActiveFlip} — a flip's
 * quantity is the offer's original size, which over-values a partially-filled sell.
 */
@RequiredArgsConstructor
public final class OpenPosition
{
	public final int itemId;
	public final int unsoldQuantity;
	public final long averageBuyPrice;
	public final Long recommendedSellPrice;
}
