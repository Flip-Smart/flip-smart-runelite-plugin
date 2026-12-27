package com.flipsmart.domain.flip;

import lombok.Data;

/**
 * Represents a completed flip (matched buy/sell pair)
 */
@Data
public class CompletedFlip
{
	private int id;

	private int itemId;

	private String itemName;

	private int quantity;

	private long buyPricePerItem;

	private long buyTotal;

	private long sellPricePerItem;

	private long sellTotal;

	private String sellTime;

	private long grossProfit;

	private long geTax;

	private long netProfit;

	private double roiPercent;

	private int flipDurationSeconds;

	private boolean isSuccessful;

	// True when the recorded price came from an offline history backfill (a
	// blended average, not a live per-fill observation) — shown as an estimate.
	private boolean priceIsEstimated;

	// True when matched buy legs exceed the item's 4h GE buy limit (possible
	// over-count from a re-emitted offer).
	private boolean quantityAnomaly;
}

