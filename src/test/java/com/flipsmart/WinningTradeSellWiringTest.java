package com.flipsmart;

import com.flipsmart.domain.flip.ActiveFlip;
import com.flipsmart.trading.OfferStore;
import java.util.Collections;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import net.runelite.client.game.ItemManager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The wiring around the winning-trade sell price: the tracker reads the live market through its
 * provider, auto-recommend floors on what the player actually paid, and the panel never pins a
 * live-market reading for the session.
 */
public class WinningTradeSellWiringTest
{
	private static final int ITEM = 11242;
	private static final long BASIS = 5_178;
	private static final long BREAKEVEN_PLUS_ONE = 5_285;
	private static final long MARKET = 5_332;

	@Mock private FlipSmartConfig config;
	@Mock private FlipSmartPlugin plugin;
	@Mock private FlipSmartApiClient apiClient;

	private GrandExchangeTracker tracker;

	@Before
	public void setUp()
	{
		MockitoAnnotations.openMocks(this);
		tracker = new GrandExchangeTracker(new PlayerSession(), apiClient, mock(ActiveFlipTracker.class),
			mock(ItemManager.class), mock(TradeActivityLog.class));
		tracker.setMarketHighProvider(id -> id == ITEM ? MARKET : null);
	}

	private static ActiveFlip flip(Long target)
	{
		ActiveFlip f = new ActiveFlip();
		f.setItemId(ITEM);
		f.setItemName("Gourmet impling jar");
		f.setAverageBuyPrice(BASIS);
		f.setRecommendedSellPrice(target);
		return f;
	}

	@Test
	public void trackerPricesALostTargetAtTheLiveMarket()
	{
		assertEquals(MARKET, tracker.resolveFocusSellPrice(flip(null)));
	}

	@Test
	public void trackerPrefersTheMarketOverATargetBelowBreakeven()
	{
		assertEquals(MARKET, tracker.resolveFocusSellPrice(flip(5_200L)));
	}

	@Test
	public void trackerKeepsAProfitableTarget()
	{
		assertEquals(5_400L, tracker.resolveFocusSellPrice(flip(5_400L)));
	}

	@Test
	public void trackerFallsBackToBreakevenWithoutAMarket()
	{
		tracker.setMarketHighProvider(id -> null);
		assertEquals(BREAKEVEN_PLUS_ONE, tracker.resolveFocusSellPrice(flip(null)));
	}

	private AutoRecommendService autoRecommend(int offset)
	{
		when(plugin.getSession()).thenReturn(new PlayerSession());
		when(plugin.getApiClient()).thenReturn(apiClient);
		when(config.priceOffset()).thenReturn(offset);
		return new AutoRecommendService(config, plugin, new OfferStore());
	}

	@Test
	public void autoRecommendBasisIsWhatThePlayerPaid()
	{
		AutoRecommendService service = autoRecommend(3);
		service.adjustments.putBuyPrice(ITEM, BASIS - 3);
		when(plugin.getRecordedBuyCost(anyInt(), anyInt())).thenReturn(BASIS);

		assertEquals(BASIS, service.sellBasis(ITEM, 100));
	}

	@Test
	public void autoRecommendBasisAddsTheOffsetToTheRecommendedBuy()
	{
		AutoRecommendService service = autoRecommend(3);
		service.adjustments.putBuyPrice(ITEM, BASIS - 3);
		when(plugin.getRecordedBuyCost(anyInt(), anyInt())).thenReturn(null);

		assertEquals(BASIS, service.sellBasis(ITEM, 100));
	}

	@Test
	public void panelDoesNotPinALiveMarketReading()
	{
		PlayerSession session = new PlayerSession();

		assertEquals(Long.valueOf(MARKET), FlipFinderPanel.resolveSmartSellPrice(flip(null), MARKET, session));
		assertNull(session.getRecommendedPrice(ITEM));
	}

	@Test
	public void panelStillPinsABreakevenPrice()
	{
		PlayerSession session = new PlayerSession();

		FlipFinderPanel.resolveSmartSellPrice(flip(null), 5_000L, session);
		assertEquals(Long.valueOf(BREAKEVEN_PLUS_ONE), session.getRecommendedPrice(ITEM));
	}
}
