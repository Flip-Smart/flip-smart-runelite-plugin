package com.flipsmart.domain.flip;

import com.google.gson.annotations.SerializedName;
import lombok.Data;

@Data
public class FlipRecommendation
{
	@SerializedName("item_id")
	private int itemId;

	@SerializedName("item_name")
	private String itemName;

	@SerializedName("buy_limit")
	private Integer buyLimit;

	@SerializedName("has_buy_limit")
	private Boolean hasBuyLimit;

	// Recommended prices (for GE offers)
	@SerializedName("recommended_buy_price")
	private long recommendedBuyPrice;

	@SerializedName("recommended_sell_price")
	private long recommendedSellPrice;

	@SerializedName("recommended_quantity")
	private int recommendedQuantity;

	private long margin;

	@SerializedName("volume_per_hour")
	private double volumePerHour;

	@SerializedName("daily_volume")
	private int dailyVolume;

	@SerializedName("risk_score")
	private double riskScore;

	@SerializedName("risk_rating")
	private String riskRating;

	@SerializedName("potential_profit")
	private long potentialProfit;

	@SerializedName("is_proven")
	private boolean proven;

}

