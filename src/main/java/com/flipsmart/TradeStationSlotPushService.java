package com.flipsmart;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;

/**
 * Pushes the player's current open Grand Exchange slot item IDs to the
 * FlipSmart backend so the "Import from RuneLite" button on the web Trade
 * Station page (issue #683 AC7) can read them back.
 *
 * Triggered every time the plugin observes a {@code GrandExchangeOfferChanged}
 * event. Debounced because individual slot fills produce a burst of events
 * (one per state transition) — we only need to push the final state of the
 * snapshot, not every intermediate one. Failed pushes are dropped silently;
 * this is best-effort cache warmth, not a critical signal.
 *
 * <p>Runs unconditionally — does not consult the {@code ff_trade_station}
 * feature flag that gates the web page. The plugin has no user-visible
 * Trade Station UI, so players see nothing whether the flag is on or off,
 * and pre-warming the cache means the web Import button works immediately
 * the moment the flag flips on for them (no "open RuneLite and wait for a
 * trade to register" experience on first use).
 */
@Slf4j
@Singleton
public class TradeStationSlotPushService
{
	private static final long DEBOUNCE_MS = 1_500L;

	private final Client client;
	private final FlipSmartApiClient apiClient;
	private final PlayerSession session;
	private final SnapshotPushScheduler scheduler = new SnapshotPushScheduler("flipsmart-trade-station-push", DEBOUNCE_MS);
	private final AtomicReference<List<Object>> lastPushed = new AtomicReference<>();

	@Inject
	public TradeStationSlotPushService(
		Client client,
		FlipSmartApiClient apiClient,
		PlayerSession session)
	{
		this.client = client;
		this.apiClient = apiClient;
		this.session = session;
	}

	/** Schedule a debounced push of the open slot item IDs captured by the event handler. */
	public void scheduleSnapshotPush(List<Integer> itemIds)
	{
		scheduler.schedule(() -> doPush(itemIds));
	}

	public void shutdown()
	{
		scheduler.shutdown();
	}

	/**
	 * Read the current GE slot item IDs. MUST be called from the client thread.
	 * Returns a deduped list preserving the slot order the player sees.
	 */
	public List<Integer> readCurrentSlotIds()
	{
		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		if (offers == null)
		{
			return new ArrayList<>();
		}
		Set<Integer> seen = new LinkedHashSet<>();
		for (GrandExchangeOffer offer : offers)
		{
			if (offer == null || offer.getState() == GrandExchangeOfferState.EMPTY)
			{
				continue;
			}
			int id = offer.getItemId();
			if (id > 0)
			{
				seen.add(id);
			}
		}
		return new ArrayList<>(seen);
	}

	void doPush(List<Integer> itemIds)
	{
		String rsn = session.getRsnSafe().orElse(null);
		if (rsn == null)
		{
			log.debug("Skipping trade-station slot push: no RSN");
			return;
		}
		List<Object> pushKey = Arrays.asList(rsn, apiClient.currentEconomy(), itemIds);
		if (pushKey.equals(lastPushed.get()))
		{
			log.debug("Skipping trade-station slot push: snapshot unchanged ({} items)",
				itemIds.size());
			return;
		}
		try
		{
			apiClient.pushTradeStationSlotsAsync(rsn, itemIds)
				.thenAccept(ok ->
				{
					if (Boolean.TRUE.equals(ok))
					{
						lastPushed.set(pushKey);
					}
				})
				.exceptionally(e ->
				{
					log.debug("Trade-station slot push failed: {}", e.getMessage());
					return null;
				});
		}
		catch (RuntimeException e)
		{
			log.debug("Trade-station slot push threw: {}", e.getMessage());
		}
	}
}
