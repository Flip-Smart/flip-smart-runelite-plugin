package com.flipsmart.api.endpoints;

import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.endpoints.Endpoints.ActiveFlipEndpoints;
import com.google.gson.Gson;
import java.util.concurrent.CompletableFuture;
import okhttp3.Request;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A zero-fill buy cancel must reach the API with pending_only=true: if the flag is
 * dropped or misspelled the API silently falls back to closing the whole position,
 * including filled stock the player still holds.
 */
public class ActiveFlipDismissRequestTest
{
	private ApiHttpTransport transport;
	private ActiveFlipEndpoints endpoints;

	@Before
	@SuppressWarnings("unchecked")
	public void setUp()
	{
		transport = mock(ApiHttpTransport.class);
		when(transport.getApiUrl()).thenReturn("http://api");
		when(transport.getGson()).thenReturn(ApiHttpTransport.snakeCase(new Gson()));
		when(transport.executeAuthenticatedAsync(any(Request.Builder.class), any(java.util.function.Function.class)))
			.thenReturn(CompletableFuture.completedFuture(true));
		endpoints = new ActiveFlipEndpoints(transport);
	}

	@SuppressWarnings("unchecked")
	private Request sentRequest()
	{
		ArgumentCaptor<Request.Builder> captor = ArgumentCaptor.forClass(Request.Builder.class);
		verify(transport).executeAuthenticatedAsync(captor.capture(), any(java.util.function.Function.class));
		return captor.getValue().build();
	}

	@Test
	public void pendingBuyDismissSendsPendingOnlyAndRsn()
	{
		endpoints.dismissPendingBuyAsync(34681, "Some Name");

		Request request = sentRequest();
		assertEquals("DELETE", request.method());
		assertEquals("http://api/transactions/active-flips/34681?pending_only=true&rsn=Some+Name",
			request.url().toString());
		assertEquals("true", request.url().queryParameter("pending_only"));
		assertEquals("Some Name", request.url().queryParameter("rsn"));
	}

	@Test
	public void pendingBuyDismissWithoutRsnStillSendsPendingOnly()
	{
		endpoints.dismissPendingBuyAsync(34681, null);

		assertEquals("http://api/transactions/active-flips/34681?pending_only=true", sentRequest().url().toString());
	}

	@Test
	public void activeFlipDismissClosesTheWholePosition()
	{
		endpoints.dismissActiveFlipAsync(34681, "Some Name");

		Request request = sentRequest();
		assertEquals("DELETE", request.method());
		assertEquals(null, request.url().queryParameter("pending_only"));
		assertEquals("Some Name", request.url().queryParameter("rsn"));
	}
}
