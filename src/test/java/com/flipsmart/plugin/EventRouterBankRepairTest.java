package com.flipsmart.plugin;

import com.flipsmart.BankSnapshotService;
import com.flipsmart.FlipSmartConfig;
import com.flipsmart.FlipSmartPlugin;
import com.flipsmart.GEHistoryService;
import com.flipsmart.GeOfferDescriptionService;
import com.flipsmart.GrandExchangeTracker;
import com.flipsmart.OfflineSyncService;
import com.flipsmart.PlayerSession;
import com.flipsmart.trading.OfferStore;
import java.util.Collections;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import org.junit.Before;
import org.junit.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Held quantities are checked against owned stock on the tick after an open bank changes. */
public class EventRouterBankRepairTest
{
	private final Map<Integer, Long> owned = Collections.singletonMap(4151, 1L);
	private Client client;
	private OfflineSyncService offlineSync;
	private EventRouter router;

	@Before
	public void setUp()
	{
		client = mock(Client.class);
		offlineSync = mock(OfflineSyncService.class);
		BankSnapshotService bank = mock(BankSnapshotService.class);
		when(bank.visibleQuantities()).thenReturn(owned);
		FlipSmartPlugin plugin = mock(FlipSmartPlugin.class);
		when(plugin.getCurrentRsnSafe()).thenReturn(java.util.Optional.of("Zezima"));
		router = new EventRouter(plugin, client, mock(FlipSmartConfig.class), mock(PlayerSession.class),
			offlineSync, bank, mock(GEHistoryService.class), mock(GeOfferDescriptionService.class),
			mock(GrandExchangeTracker.class), new OfferStore());
	}

	private void bankChanges()
	{
		ItemContainer container = mock(ItemContainer.class);
		when(container.getItems()).thenReturn(new Item[0]);
		router.onItemContainerChanged(new ItemContainerChanged(InventoryID.BANK.getId(), container));
	}

	private void openBank()
	{
		Widget root = mock(Widget.class);
		when(client.getWidget(InterfaceID.BANKMAIN, 0)).thenReturn(root);
	}

	@Test
	public void checksOnceOnTheTickAfterTheChange()
	{
		openBank();
		bankChanges();
		verify(offlineSync, never()).capHeldToOwned(any());
		router.onGameTick(new GameTick());
		router.onGameTick(new GameTick());
		verify(offlineSync, times(1)).capHeldToOwned(owned);
	}

	@Test
	public void ignoresABankThatIsNotOpen()
	{
		bankChanges();
		router.onGameTick(new GameTick());
		verify(offlineSync, never()).capHeldToOwned(any());
	}
}
