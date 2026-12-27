package com.flipsmart.domain.flip;

import lombok.Data;

/**
 * Represents an active flip (item bought but not yet sold)
 */
@Data
public class ActiveFlip
{
	private int itemId;

	private String itemName;

	private int totalQuantity;

	private int originalQuantity;

	private long averageBuyPrice;

	private long totalInvested;

	private String firstBuyTime;

	private String lastBuyTime;

	private int transactionCount;

	private Long recommendedSellPrice;

	private int orderQuantity;

	private String sellPlacedTime;

	private String phase;  // "buy" or "sell"
}

