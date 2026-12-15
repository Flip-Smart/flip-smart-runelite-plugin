package com.flipsmart;

import static org.junit.Assert.assertEquals;

import com.flipsmart.util.GpUtils;
import org.junit.Test;

public class RecommendedStatusTextTest
{
	private static final String SUMMARY = "Conservative | 8 suggestions";

	@Test
	public void showsCashStackInFullOnItsOwnLine()
	{
		assertEquals("<html>" + SUMMARY + "<br>Cash stack: " + GpUtils.formatGPExact(3_412_556L) + " gp</html>",
			FlipFinderPanel.recommendedStatusText(SUMMARY, 3_412_556L, false));
	}

	@Test
	public void hidesCashLineWhenOverrideIndicatorShowsIt()
	{
		assertEquals(SUMMARY, FlipFinderPanel.recommendedStatusText(SUMMARY, 3_412_556L, true));
	}

	@Test
	public void omitsCashLineWhenCashUnknown()
	{
		assertEquals(SUMMARY, FlipFinderPanel.recommendedStatusText(SUMMARY, null, false));
	}
}
