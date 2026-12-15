package com.flipsmart.ui.panel;

import com.flipsmart.domain.flip.FlipRecommendation;
import java.util.Comparator;
import lombok.Getter;

public enum RecommendationSort
{
	RANK("Rank", (a, b) -> 0),
	PROFIT("Profit", Comparator.comparingLong(FlipRecommendation::getPotentialProfit).reversed()),
	MARGIN("Margin", Comparator.comparingLong((FlipRecommendation r) -> r.getMargin() - r.getGeTax()).reversed()),
	VOLUME("Volume", Comparator.comparingInt(FlipRecommendation::getDailyVolume).reversed());

	@Getter
	private final String label;
	private final Comparator<FlipRecommendation> itemComparator;

	RecommendationSort(String label, Comparator<FlipRecommendation> itemComparator)
	{
		this.label = label;
		this.itemComparator = itemComparator;
	}

	public Comparator<FlipRecommendation> comparator()
	{
		return itemComparator;
	}
}
