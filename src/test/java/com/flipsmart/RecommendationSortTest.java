package com.flipsmart;

import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.ui.panel.RecommendationSort;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class RecommendationSortTest
{
	private static FlipRecommendation rec(String name, long profit, int volume, long margin, long geTax)
	{
		FlipRecommendation r = new FlipRecommendation();
		r.setItemName(name);
		r.setPotentialProfit(profit);
		r.setDailyVolume(volume);
		r.setMargin(margin);
		r.setGeTax(geTax);
		return r;
	}

	private static List<String> sorted(RecommendationSort sort)
	{
		List<FlipRecommendation> list = new ArrayList<>(Arrays.asList(
			rec("banana", 100, 900, 500, 50), rec("Cherry", 300, 100, 40, 2), rec("apple", 200, 500, 520, 100)));
		list.sort(sort.comparator());
		return list.stream().map(FlipRecommendation::getItemName).collect(Collectors.toList());
	}

	@Test
	public void rankKeepsTheAlgorithmOrder()
	{
		assertEquals(Arrays.asList("banana", "Cherry", "apple"), sorted(RecommendationSort.RANK));
	}

	@Test
	public void profitSortsHighToLow()
	{
		assertEquals(Arrays.asList("Cherry", "apple", "banana"), sorted(RecommendationSort.PROFIT));
	}

	@Test
	public void volumeSortsHighToLow()
	{
		assertEquals(Arrays.asList("banana", "apple", "Cherry"), sorted(RecommendationSort.VOLUME));
	}

	@Test
	public void marginSortsByAfterTaxMarginHighToLow()
	{
		// apple has the higher raw margin (520 vs 500) but the lower after-tax margin (420 vs 450)
		assertEquals(Arrays.asList("banana", "apple", "Cherry"), sorted(RecommendationSort.MARGIN));
	}

	@Test
	public void tabsReadRankProfitMarginVolume()
	{
		assertEquals(Arrays.asList(RecommendationSort.RANK, RecommendationSort.PROFIT,
			RecommendationSort.MARGIN, RecommendationSort.VOLUME), Arrays.asList(RecommendationSort.values()));
	}
}
