package com.flipsmart;

import com.flipsmart.domain.flip.FlipRecommendation;
import com.flipsmart.ui.panel.RecommendationSort;
import com.flipsmart.util.GeTax;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class RecommendationSortTest
{
	private static FlipRecommendation rec(String name, long profit, int volume, long buy, long sell, long apiMargin)
	{
		FlipRecommendation r = new FlipRecommendation();
		r.setItemId(4151);
		r.setItemName(name);
		r.setPotentialProfit(profit);
		r.setDailyVolume(volume);
		r.setRecommendedBuyPrice(buy);
		r.setRecommendedSellPrice(sell);
		r.setMargin(apiMargin);
		return r;
	}

	private static List<String> sorted(RecommendationSort sort)
	{
		List<FlipRecommendation> list = new ArrayList<>(Arrays.asList(
			rec("banana", 100, 900, 10_000, 20_000, 0), rec("Cherry", 300, 100, 1_000, 1_100, 999_999),
			rec("apple", 200, 500, 1_000_000, 1_030_000, 0)));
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
	public void marginSortsByTheCardsAfterTaxMarginHighToLow()
	{
		GeTax.setHardcoreWorld(false);
		// apple has the wider spread (30,000 vs 10,000) but less left after tax (9,400 vs 9,600);
		// Cherry's large API margin field must not affect the order
		assertEquals(Arrays.asList("banana", "apple", "Cherry"), sorted(RecommendationSort.MARGIN));
	}

	@Test
	public void tabsReadRankProfitMarginVolume()
	{
		assertEquals(Arrays.asList(RecommendationSort.RANK, RecommendationSort.PROFIT,
			RecommendationSort.MARGIN, RecommendationSort.VOLUME), Arrays.asList(RecommendationSort.values()));
	}
}
