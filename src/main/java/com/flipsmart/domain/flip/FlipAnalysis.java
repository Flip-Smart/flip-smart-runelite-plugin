package com.flipsmart.domain.flip;

import lombok.Data;

@Data
public class FlipAnalysis
{
	private int itemId;

	private String itemName;

	private boolean members;

	private Integer buyLimit;

	private CurrentPrices currentPrices;

	private Liquidity liquidity;
	private Risk risk;

	private HistoricalData historicalData;

	@Data
	public static class CurrentPrices
	{
		private Long high;
		private Long low;

		private Long geTax;

		private Double roiPercent;
	}

	@Data
	public static class Liquidity
	{
		private Double score;
		private String rating;

		private Double totalVolumePerHour;
	}

	@Data
	public static class Risk
	{
		private Double score;
		private String rating;
	}

	@Data
	public static class HistoricalData
	{
		private String timeframe;

		private Long avgPrice;
	}

}

