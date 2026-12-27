package com.flipsmart.exit;

import lombok.Getter;
import lombok.Setter;

/** One occupied GE slot the Exit Trades flow must unwind. Phase mutates as the player acts. */
@Getter
public final class ExitSlotTarget
{
	private final int slot;
	private final int itemId;
	private final String itemName;
	private final boolean buy;
	private final long buyBasis;
	@Setter
	private ExitPhase phase;
	@Setter
	private int heldQuantity; // stock bought from a cancelled/filled buy, remembered across the collect lag

	ExitSlotTarget(int slot, int itemId, String itemName, boolean buy, long buyBasis)
	{
		this.slot = slot;
		this.itemId = itemId;
		this.itemName = itemName;
		this.buy = buy;
		this.buyBasis = buyBasis;
		this.phase = buy ? ExitPhase.PENDING_CANCEL : ExitPhase.PENDING;
	}

}
