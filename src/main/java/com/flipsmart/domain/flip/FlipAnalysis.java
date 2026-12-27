package com.flipsmart.domain.flip;

import lombok.Data;

@Data
public class FlipAnalysis
{
	private Integer buyLimit;

	private CurrentPrices currentPrices;

	private Liquidity liquidity;
	private Risk risk;

	@Data
	public static class CurrentPrices
	{
		private Long high;
		private Long low;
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


}

