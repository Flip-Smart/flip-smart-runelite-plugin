package com.flipsmart;

import com.flipsmart.domain.offer.OfferSignal;
import com.flipsmart.trading.OfferStore;
import java.lang.reflect.Field;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.ConfigSync;
import org.junit.Before;
import org.junit.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Closing RuneLite never calls a plugin's shutDown(); it posts ConfigSync and saves. Without saving
 * there, a client closed while logged in restarts on the state it had at login.
 */
public class ConfigSyncPersistenceTest
{
	private OfflineSyncService offlineSync;
	private OfferStore store;
	private PlayerSession session;
	private EventBus eventBus;

	@Before
	public void setUp() throws Exception
	{
		FlipSmartPlugin plugin = new FlipSmartPlugin();
		offlineSync = mock(OfflineSyncService.class);
		store = new OfferStore();
		set(plugin, "offlineSyncService", offlineSync);
		set(plugin, "offerStore", store);
		session = mock(PlayerSession.class);
		when(session.isOfflineSyncCompleted()).thenReturn(true);
		set(plugin, "session", session);
		eventBus = new EventBus();
		eventBus.register(plugin);
	}

	private static void set(FlipSmartPlugin plugin, String name, Object value) throws Exception
	{
		Field f = FlipSmartPlugin.class.getDeclaredField(name);
		f.setAccessible(true);
		f.set(plugin, value);
	}

	@Test
	public void savesOfferStateWhenRuneLiteSavesConfig()
	{
		store.apply(new OfferSignal(0, GrandExchangeOfferState.BUYING, 555, "i555", 10, 100, 5, 500L), 1000L);
		eventBus.post(new ConfigSync());
		verify(offlineSync).persistOfferState();
	}

	@Test
	public void leavesThePreviousSessionsSaveAloneUntilTheOfflineSyncHasReadIt()
	{
		when(session.isOfflineSyncCompleted()).thenReturn(false);
		store.apply(new OfferSignal(0, GrandExchangeOfferState.BUYING, 555, "i555", 10, 100, 5, 500L), 1000L);
		eventBus.post(new ConfigSync());
		verify(offlineSync, never()).persistOfferState();
	}

	@Test
	public void savesNothingWhenNoOffersAreTracked()
	{
		eventBus.post(new ConfigSync());
		verify(offlineSync, never()).persistOfferState();
	}
}
