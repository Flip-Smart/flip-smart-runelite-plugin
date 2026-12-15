package com.flipsmart.ui.panel;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class PanelFormatBuyLimitTest
{
	@Test
	public void quantityLineShowsRealLimit()
	{
		assertEquals("Qty: 500 (Limit: 1000)", PanelFormat.formatQuantityLine(500, 1000, true));
	}

	@Test
	public void quantityLineTreatsMissingFlagAsLimited()
	{
		assertEquals("Qty: 500 (Limit: 1000)", PanelFormat.formatQuantityLine(500, 1000, null));
	}

	@Test
	public void quantityLineShowsNoLimitWhenApiSaysSo()
	{
		assertEquals("Qty: 15040 (No limit)", PanelFormat.formatQuantityLine(15040, 15040, false));
	}

	@Test
	public void quantityLineShowsNoLimitWhenLimitMissing()
	{
		assertEquals("Qty: 1 (No limit)", PanelFormat.formatQuantityLine(1, null, null));
	}

	@Test
	public void analysisBuyLimitStates()
	{
		assertEquals("?", PanelFormat.formatBuyLimit(false, null));
		assertEquals("None", PanelFormat.formatBuyLimit(true, null));
		assertEquals(PanelFormat.formatGP(15000), PanelFormat.formatBuyLimit(true, 15000));
	}
}
