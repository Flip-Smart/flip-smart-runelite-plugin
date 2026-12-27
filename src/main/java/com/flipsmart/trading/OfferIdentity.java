package com.flipsmart.trading;

import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;

/**
 * Identity of one Grand Exchange order.
 *
 * <p>Deliberately excludes price, total quantity and fill count. Those drift while an order is
 * live — a partial buy re-reads a different total, a relist changes price — and keying on them
 * made a still-live order fail to match itself. Generation separates successive orders that
 * reuse the same slot, so a new order never inherits the previous one's progress.</p>
 */
@EqualsAndHashCode
@RequiredArgsConstructor(staticName = "of")
public final class OfferIdentity
{
	private final int slot;
	private final int itemId;
	private final boolean buy;
	private final int generation;

	/** Stable string form, used as the persisted watermark key. */
	@Override
	public String toString()
	{
		return slot + ":" + itemId + ":" + (buy ? "b" : "s") + ":" + generation;
	}
}
