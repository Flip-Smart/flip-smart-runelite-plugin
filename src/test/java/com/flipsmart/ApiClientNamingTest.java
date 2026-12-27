package com.flipsmart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import com.flipsmart.api.dto.Dtos.ActiveFlipsResponse;
import com.flipsmart.domain.flip.ActiveFlip;
import com.google.gson.Gson;
import okhttp3.OkHttpClient;
import org.junit.Test;

/** The client is handed RuneLite's plain Gson and must apply the API's snake_case names itself. */
public class ApiClientNamingTest
{
	private final FlipSmartApiClient client =
		new FlipSmartApiClient(mock(FlipSmartConfig.class), new Gson(), new OkHttpClient());

	@Test
	public void readsSnakeCaseResponses()
	{
		ActiveFlipsResponse parsed = client.parse(
			"{\"total_invested\":5,\"active_flips\":[{\"item_id\":7}]}", ActiveFlipsResponse.class);

		assertEquals(5L, parsed.getTotalInvested());
		assertEquals(7, parsed.getActiveFlips().get(0).getItemId());
	}

	@Test
	public void writesSnakeCaseRequests()
	{
		assertTrue(client.getGson().toJsonTree(new ActiveFlip()).getAsJsonObject().has("item_id"));
	}
}
