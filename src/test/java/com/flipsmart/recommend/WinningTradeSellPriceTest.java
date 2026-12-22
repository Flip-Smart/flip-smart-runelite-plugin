package com.flipsmart.recommend;

import com.flipsmart.FocusedFlip;
import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.util.GeTax;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * A winning position whose sell target was lost (e.g. after a relog) must be priced off the
 * live market, and the player's price offset must never pull a profitable price below
 * breakeven. Numbers mirror a real case: bought at 5,178 gp with a 3 gp offset, the plugin
 * listed at 5,282 gp (1 gp loss each after tax) while the market paid ~5,330 gp.
 */
public class WinningTradeSellPriceTest
{
	private static final int ITEM = 11242;
	private static final long BASIS = 5_178;
	private static final long BREAKEVEN = 5_283;
	private static final long MARKET = 5_332;
	private static final int OFFSET = 3;

	private static ActiveFlip lostTargetFlip()
	{
		ActiveFlip f = new ActiveFlip();
		f.setItemId(ITEM);
		f.setItemName("Gourmet impling jar");
		f.setAverageBuyPrice(BASIS);
		return f;
	}

	@Test
	public void breakevenIsExactUnderFlooredTax()
	{
		assertEquals(BREAKEVEN, GeTax.breakevenSellPrice(ITEM, BASIS));
	}

	@Test
	public void lostTargetIsPricedAtTheMarketWhenWinning()
	{
		assertEquals(Long.valueOf(MARKET), SmartSellPricer.calculateSmartSellPrice(lostTargetFlip(), MARKET));
	}

	@Test
	public void lostTargetStaysAtMinProfitableWhenTheMarketIsBelowBreakeven()
	{
		assertEquals(Long.valueOf(SmartSellPricer.calculateMinProfitableSellPrice(BASIS)),
			SmartSellPricer.calculateSmartSellPrice(lostTargetFlip(), 5_200L));
	}

	@Test
	public void basisFallbackUsesTheMarketOnlyWhenItClearsBreakeven()
	{
		long minProfitable = SmartSellPricer.calculateMinProfitableSellPrice(BASIS);
		assertEquals(MARKET, SmartSellPricer.basisFallbackPrice(BASIS, MARKET));
		assertEquals(minProfitable, SmartSellPricer.basisFallbackPrice(BASIS, 5_200L));
		assertEquals(minProfitable, SmartSellPricer.basisFallbackPrice(BASIS, null));
		assertEquals(0, SmartSellPricer.basisFallbackPrice(0, MARKET));
	}

	@Test
	public void manualSellFallbackUsesTheMarketWhenWinning()
	{
		assertEquals(Long.valueOf(MARKET), ManualSellFocus.resolveSellPrice(null, null, BASIS, MARKET));
	}

	@Test
	public void offsetNeverPushesAProfitablePriceBelowBreakeven()
	{
		long minProfitable = SmartSellPricer.calculateMinProfitableSellPrice(BASIS);
		FocusedFlip focus = FocusedFlip.forSell(ITEM, "jar", minProfitable, 100, OFFSET, BASIS);
		assertEquals("5,285 - 3 would be 5,282, a 1 gp loss each", BREAKEVEN, focus.getSellPrice());
	}

	@Test
	public void offsetStillAppliesWhenItStaysAboveBreakeven()
	{
		FocusedFlip focus = FocusedFlip.forSell(ITEM, "jar", MARKET, 100, OFFSET, BASIS);
		assertEquals(MARKET - OFFSET, focus.getSellPrice());
	}

	@Test
	public void deliberateLossExitKeepsTheFullOffset()
	{
		FocusedFlip focus = FocusedFlip.forSell(ITEM, "jar", 5_200, 100, OFFSET, BASIS);
		assertEquals(5_200 - OFFSET, focus.getSellPrice());
	}

	@Test
	public void unknownBasisKeepsTheFullOffset()
	{
		FocusedFlip focus = FocusedFlip.forSell(ITEM, "jar", 5_285, 100, OFFSET, 0);
		assertEquals(5_282, focus.getSellPrice());
	}
}
