package com.flipsmart.api.dto;

import com.flipsmart.api.ApiHttpTransport;
import com.flipsmart.api.dto.Dtos.EntitlementsResponse;

import com.google.gson.Gson;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins entitlement parsing: an rsn is blocked only when {@code rsn_entitlement.status == "blocked"},
 * and null, missing or empty payloads are safe. Premium is deliberately not read from this payload.
 */
public class EntitlementsResponseTest
{
	private final Gson gson = ApiHttpTransport.snakeCase(new Gson());

	private EntitlementsResponse parse(String json)
	{
		return EntitlementsResponse.fromJson(gson, json);
	}

	@Test
	public void unreadPremiumShapeDoesNotStopBlockParsing()
	{
		// Premium comes from the flip-finder payload only, so whatever shape it has here is ignored.
		EntitlementsResponse r = parse("{\"is_premium\":{},\"rsn_entitlement\":{\"status\":\"blocked\"}}");
		assertTrue("premium shape must not abort rsn parsing", r.isRsnBlocked());
	}

	// ---- rsn-entitlement branches ----

	@Test
	public void rsnBlockedWhenStatusBlocked()
	{
		assertTrue(parse("{\"rsn_entitlement\":{\"status\":\"blocked\"}}").isRsnBlocked());
	}

	@Test
	public void rsnNotBlockedWhenStatusOther()
	{
		assertFalse(parse("{\"rsn_entitlement\":{\"status\":\"active\"}}").isRsnBlocked());
	}

	@Test
	public void rsnNotBlockedWhenStatusMissing()
	{
		assertFalse(parse("{\"rsn_entitlement\":{}}").isRsnBlocked());
	}

	@Test
	public void rsnNotBlockedWhenEntitlementNull()
	{
		assertFalse(parse("{\"rsn_entitlement\":null}").isRsnBlocked());
	}

	@Test
	public void rsnNotBlockedWhenEntitlementMissing()
	{
		assertFalse(parse("{}").isRsnBlocked());
	}

	// ---- whole-body safety ----

	@Test
	public void emptyBodyIsNotBlocked()
	{
		EntitlementsResponse r = parse("");
		assertFalse(r.isRsnBlocked());
	}

	@Test
	public void nullBodyIsNotBlocked()
	{
		EntitlementsResponse r = parse(null);
		assertFalse(r.isRsnBlocked());
	}

	@Test
	public void blockedEvenWhenPremium()
	{
		EntitlementsResponse r = parse("{\"is_premium\":true,\"rsn_entitlement\":{\"status\":\"blocked\"}}");
		assertTrue(r.isRsnBlocked());
	}
}
