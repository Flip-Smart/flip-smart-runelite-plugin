package com.flipsmart.api.endpoints;

import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.endpoints.Endpoints.FavoritesEndpoints;
import com.flipsmart.api.endpoints.Endpoints.FlipsEndpoints;

import java.util.concurrent.CompletableFuture;
import okhttp3.Request;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class FavoritesEndpointsTest
{
	@Test
	public void appendFavoritesOnlyAddsParamOnlyWhenTrue()
	{
		StringBuilder on = new StringBuilder("http://x/flip-finder?limit=10");
		FlipsEndpoints.appendFavoritesOnly(on, true);
		assertTrue(on.toString().endsWith("&favorites_only=true"));

		StringBuilder off = new StringBuilder("http://x/flip-finder?limit=10");
		FlipsEndpoints.appendFavoritesOnly(off, false);
		assertFalse(off.toString().contains("favorites_only"));
	}

	@Test
	public void favoriteTogglePathsAreCorrect()
	{
		ApiHttpTransport transport = mock(ApiHttpTransport.class);
		when(transport.getApiUrl()).thenReturn("http://api");
		when(transport.executeAuthenticatedAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
		FavoritesEndpoints favorites = new FavoritesEndpoints(transport);

		favorites.addFavoriteAsync(4151);
		favorites.removeFavoriteAsync(4151);
		favorites.getFavoritesAsync();

		ArgumentCaptor<Request.Builder> sent = ArgumentCaptor.forClass(Request.Builder.class);
		verify(transport, times(3)).executeAuthenticatedAsync(sent.capture(), any());
		StringBuilder calls = new StringBuilder();
		for (Request.Builder builder : sent.getAllValues())
		{
			Request request = builder.build();
			calls.append(request.method()).append(' ').append(request.url()).append('\n');
		}
		assertEquals("POST http://api/plugin/favorites/4151\nDELETE http://api/plugin/favorites/4151\n"
			+ "GET http://api/plugin/favorites\n", calls.toString());
	}
}
