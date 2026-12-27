package com.flipsmart;
import com.flipsmart.api.dto.Dtos.WikiPrice;
import com.flipsmart.domain.offer.OfferRecord;
import com.flipsmart.domain.offer.OfferState;
import com.flipsmart.api.dto.Dtos.OfferAdviceRequest;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class ActiveOfferSnapshotTest
{
	private static OfferRecord sellOffer(int itemId, int totalQty, int price, int filled, long now)
	{
		OfferRecord offer = OfferRecord.newOffer(1, 0, itemId, "Item", false, totalQty, price, now);
		return filled > 0 ? offer.withFill(filled, 0L, OfferState.PARTIAL_FILL, now) : offer;
	}

	private static OfferRecord buyOffer(int itemId, int totalQty, int price, long now)
	{
		return OfferRecord.newOffer(1, 0, itemId, "Item", true, totalQty, price, now);
	}

	@Test
	public void buildsSellSnapshotWithMarketAndBuyPrice()
	{
		OfferRecord offer = sellOffer(12345, 10, 1000, 2, 1781035200000L);
		WikiPrice market = new WikiPrice(1080, 1020);

		OfferAdviceRequest req = ActiveOfferAdvisorService.buildSnapshot(offer, market, 990L, 600000, null, ActiveOfferAdvisorService.CourierState.EMPTY);

		assertEquals(12345, req.getItemId());
		assertEquals("high_vol", req.getPool());
		assertEquals("sell", req.getSide());
		assertEquals("initial", req.getStage());
		assertEquals("2026-06-09T20:00:00Z", req.getListedAt());
		assertEquals("2026-06-09T20:00:00Z", req.getLastFillAt());
		assertEquals(1000, req.getListedPrice());
		assertEquals(10, req.getListedQuantity());
		assertEquals(2, req.getFilledQuantity());
		assertEquals(Long.valueOf(1080), req.getCurrentMarketHigh());
		assertEquals(Long.valueOf(1020), req.getCurrentMarketLow());
		assertEquals(Long.valueOf(990), req.getUserAvgBuyPrice());
	}

	@Test
	public void classifiesHighVolFromDailyVolume()
	{
		OfferRecord offer = buyOffer(1, 1, 5, System.currentTimeMillis());
		OfferAdviceRequest req = ActiveOfferAdvisorService.buildSnapshot(offer, null, null, 600000, null, ActiveOfferAdvisorService.CourierState.EMPTY);
		assertEquals("high_vol", req.getPool());
		assertEquals("buy", req.getSide());
		assertNull(req.getCurrentMarketHigh());
		assertNull(req.getUserAvgBuyPrice());
	}

	@Test
	public void buyOfferCarriesUserAvgBuyPriceForDecayExit()
	{
		// AC2 (#918): a partially-filled buy needs its avg buy price so the backend
		// can compute the decaying position margin.
		OfferRecord offer = buyOffer(1, 1, 5, System.currentTimeMillis());
		OfferAdviceRequest req = ActiveOfferAdvisorService.buildSnapshot(offer, null, 990L, 100000, null, ActiveOfferAdvisorService.CourierState.EMPTY);
		assertEquals("mid_vol", req.getPool());
		assertEquals(Long.valueOf(990), req.getUserAvgBuyPrice());
	}

	@Test
	public void buildsSnapshotWithCourierState()
	{
		OfferRecord offer = buyOffer(4151, 10, 100000, System.currentTimeMillis());
		ActiveOfferAdvisorService.CourierState courier =
			new ActiveOfferAdvisorService.CourierState(9000L, 1, 0.1);

		OfferAdviceRequest req = ActiveOfferAdvisorService.buildSnapshot(
			offer, new WikiPrice(95000, 94000), 90000L, 100000, 10000L, courier);

		assertEquals(Long.valueOf(10000), req.getOriginalMargin());
		assertEquals(Long.valueOf(9000), req.getPreviousPositionMargin());
		assertEquals(1, req.getConsecutiveMarginDecreases());
		assertEquals(0.1, req.getCumulativeMarginReductionPct(), 1e-9);
		assertEquals(Long.valueOf(90000), req.getUserAvgBuyPrice());
	}

	@Test
	public void fourArgSnapshotDefaultsCourierStateToEmpty()
	{
		OfferRecord offer = buyOffer(1, 1, 5, System.currentTimeMillis());
		OfferAdviceRequest req = ActiveOfferAdvisorService.buildSnapshot(offer, null, null, 100000, null, ActiveOfferAdvisorService.CourierState.EMPTY);
		assertNull(req.getOriginalMargin());
		assertNull(req.getPreviousPositionMargin());
		assertEquals(0, req.getConsecutiveMarginDecreases());
		assertEquals(0.0, req.getCumulativeMarginReductionPct(), 1e-9);
	}

	@Test
	public void aggressiveGateRelaysMarginOnlyWhenOn()
	{
		assertNull("margin must not be relayed when the aggressive advisor is off",
			ActiveOfferAdvisorService.relayedMargin(false, 5000L));
		assertEquals(Long.valueOf(5000), ActiveOfferAdvisorService.relayedMargin(true, 5000L));
	}

	@Test
	public void aggressiveGateRelaysCourierOnlyWhenOn()
	{
		ActiveOfferAdvisorService.CourierState courier =
			new ActiveOfferAdvisorService.CourierState(9000L, 2, 0.2);
		assertSame("courier must be EMPTY when the aggressive advisor is off",
			ActiveOfferAdvisorService.CourierState.EMPTY,
			ActiveOfferAdvisorService.relayedCourier(false, courier));
		assertSame(courier, ActiveOfferAdvisorService.relayedCourier(true, courier));
	}
}
