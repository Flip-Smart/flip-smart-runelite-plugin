package com.flipsmart;
import com.flipsmart.api.dto.Dtos.SellPriceCheckRequest;

import com.google.gson.JsonObject;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SellPriceCheckBodyTest
{
	@Test
	public void includesAllFieldsForTwelveHour()
	{
		SellPriceCheckRequest req = SellPriceCheckRequest.builder()
			.itemId(561)
			.originalSellPrice(200)
			.currentMarketHigh(190)
			.dailyVolume(5_000_000)
			.timeframe("12h")
			.style("balanced")
			.rsn("Zezima")
			.build();

		JsonObject body = com.flipsmart.api.ApiHttpTransport.snakeCase(new com.google.gson.Gson()).toJsonTree(req).getAsJsonObject();

		assertEquals(561, body.get("item_id").getAsInt());
		assertEquals(200, body.get("original_sell_price").getAsInt());
		assertEquals(190, body.get("current_market_high").getAsInt());
		assertEquals(5_000_000, body.get("daily_volume").getAsInt());
		assertEquals("12h", body.get("timeframe").getAsString());
		assertEquals("balanced", body.get("style").getAsString());
		assertEquals("Zezima", body.get("rsn").getAsString());
	}

	@Test
	public void omitsNullTimeframeAndStyle()
	{
		SellPriceCheckRequest req = SellPriceCheckRequest.builder()
			.itemId(1).originalSellPrice(5).currentMarketHigh(4).dailyVolume(100)
			.build();
		JsonObject body = com.flipsmart.api.ApiHttpTransport.snakeCase(new com.google.gson.Gson()).toJsonTree(req).getAsJsonObject();
		assertFalse(body.has("timeframe"));
		assertFalse(body.has("style"));
		assertFalse(body.has("rsn"));
		assertTrue(body.has("item_id"));
	}
}
