package com.flipsmart.plugin;

import com.flipsmart.AutoRecommendService;
import com.flipsmart.BankSnapshotService;
import com.flipsmart.FlipSmartConfig;
import com.flipsmart.FlipSmartPlugin;
import com.flipsmart.GEHistoryService;
import com.flipsmart.GeOfferDescriptionService;
import com.flipsmart.GrandExchangeTracker;
import com.flipsmart.OfflineSyncService;
import com.flipsmart.PlayerSession;
import com.flipsmart.recommend.ActionDecision;
import com.flipsmart.recommend.ActionStep;
import com.flipsmart.trading.OfferStore;

import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.InventoryID;
import net.runelite.api.MenuEntry;
import net.runelite.api.ScriptID;
import net.runelite.api.events.BeforeRender;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GrandExchangeOfferChanged;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.PostMenuSort;
import net.runelite.api.events.ScriptCallbackEvent;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.events.WorldChanged;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.events.ConfigChanged;

/**
 * Routes RuneLite EventBus events to the appropriate collaborators.
 *
 * The {@code @Subscribe} methods stay physically on {@link FlipSmartPlugin}
 * (RuneLite scans the registered plugin object for them) but are reduced to thin
 * stubs that delegate here. The handler bodies that depend only on injected
 * collaborators and already-exposed plugin hooks were moved verbatim into this
 * class. A couple of handlers ({@code onGameTick}, {@code onVarClientIntChanged})
 * remain coupled to plugin-private mutable state set during startUp; for those,
 * the router delegates straight back to the plugin so the behavior and ordering
 * are preserved exactly.
 */
public class EventRouter
{
	private static final String CONFIG_GROUP = "flipsmart";
	private static final int INVENTORY_CONTAINER_ID = 93;

	private final FlipSmartPlugin plugin;
	private final Client client;
	private final FlipSmartConfig config;
	private final PlayerSession session;
	private final OfflineSyncService offlineSyncService;
	private final BankSnapshotService bankSnapshotService;
	private final GEHistoryService geHistoryService;
	private final GeOfferDescriptionService geOfferDescriptionService;
	private final GrandExchangeTracker grandExchangeTracker;
	private final OfferStore offerStore;
	private boolean bankChanged;

	public EventRouter(FlipSmartPlugin plugin, Client client, FlipSmartConfig config,
		PlayerSession session, OfflineSyncService offlineSyncService,
		BankSnapshotService bankSnapshotService, GEHistoryService geHistoryService,
		GeOfferDescriptionService geOfferDescriptionService, GrandExchangeTracker grandExchangeTracker,
		OfferStore offerStore)
	{
		this.plugin = plugin;
		this.client = client;
		this.config = config;
		this.session = session;
		this.offlineSyncService = offlineSyncService;
		this.bankSnapshotService = bankSnapshotService;
		this.geHistoryService = geHistoryService;
		this.geOfferDescriptionService = geOfferDescriptionService;
		this.grandExchangeTracker = grandExchangeTracker;
		this.offerStore = offerStore;
	}

	public void onConfigChanged(ConfigChanged configChanged)
	{
		if (!CONFIG_GROUP.equals(configChanged.getGroup()))
		{
			return;
		}

		if ("showFlipFinder".equals(configChanged.getKey()))
		{
			// Add/remove the sidebar panel live so the toggle takes effect without a
			// plugin or client restart.
			if (config.showFlipFinder())
			{
				plugin.showFlipFinderPanel();
			}
			else
			{
				plugin.hideFlipFinderPanel();
			}
		}

		if ("enableAutoRecommend".equals(configChanged.getKey()) && plugin.getFlipFinderPanel() != null)
		{
			plugin.getFlipFinderPanel().setAutoRecommendVisible(config.enableAutoRecommend());
		}

		if ("f2pMode".equals(configChanged.getKey()) && plugin.getFlipFinderPanel() != null)
		{
			plugin.getFlipFinderPanel().refresh();
		}

		if (("cashstackOverrideEnabled".equals(configChanged.getKey())
			|| "cashstackOverrideAmount".equals(configChanged.getKey())) && plugin.getFlipFinderPanel() != null)
		{
			plugin.getFlipFinderPanel().updateCashstackOverrideIndicator();
			plugin.getFlipFinderPanel().refresh();
		}
	}

	public void onGameStateChanged(GameStateChanged gameStateChanged)
	{
		GameState gameState = gameStateChanged.getGameState();

		if (gameState == GameState.LOGGING_IN || gameState == GameState.HOPPING || gameState == GameState.CONNECTION_LOST)
		{
			session.onLoginStateChange(client.getTickCount());

			// These transitions clear offlineSyncCompleted, so the sync will run again on the
			// LOGGED_IN that follows. GEHistoryService has to be cleared with it: its
			// historyReadThisSession latch used to survive here (only LOGIN_SCREEN reset it),
			// so any session in which the player had opened the History tab once silently
			// dropped every offline fill across every later hop and reconnect.
			geHistoryService.reset();

			if (!offerStore.export().isEmpty())
			{
				offlineSyncService.persistOfferState();
			}
		}

		if (gameState == GameState.LOGIN_SCREEN)
		{
			plugin.handleLogoutState();
		}

		if (gameState == GameState.LOGGED_IN)
		{
			plugin.handleLoggedInState();
		}
	}

	public void onWorldChanged(WorldChanged event)
	{
		plugin.updateMembersWorldCache();
		if (plugin.getFlipFinderPanel() != null)
		{
			plugin.getFlipFinderPanel().refresh();
		}
	}

	public void onGameTick(GameTick event)
	{
		plugin.onGameTickHandler(event);
		// By the tick, everything a withdrawal or deposit moved has landed; on the bank event alone the
		// items can be in neither container. An unopened bank's contents may be stale.
		if (bankChanged)
		{
			bankChanged = false;
			Widget bank = client.getWidget(InterfaceID.BANKMAIN, 0);
			if (bank != null && !bank.isHidden())
			{
				offlineSyncService.capHeldToOwned(bankSnapshotService.visibleQuantities());
			}
		}
	}

	public void onItemContainerChanged(ItemContainerChanged event)
	{
		int containerId = event.getContainerId();

		if (containerId == INVENTORY_CONTAINER_ID)
		{
			plugin.updateCashStack();
			return;
		}

		if (containerId == InventoryID.BANK.getId())
		{
			bankChanged = true;
			session.setBankGp(FlipSmartPlugin.gpIn(event.getItemContainer()));
			bankSnapshotService.onBankContainerChanged(plugin.getCurrentRsnSafe().orElse(null));
		}
	}

	public void onScriptPostFired(ScriptPostFired event)
	{
		if (event.getScriptId() != ScriptID.GE_OFFERS_SETUP_BUILD)
		{
			return;
		}

		if (geOfferDescriptionService != null)
		{
			geOfferDescriptionService.onSetupBuildScriptPostFired();
		}

		int openItemId = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);

		// Lock the recommendation as soon as the setup panel builds — the selected
		// item if one is already chosen, otherwise the focused recommendation, so a
		// refresh can't swap it during the empty-open to search window.
		if (plugin.getAutoRecommendService() != null)
		{
			plugin.getAutoRecommendService().acquireOfferLockForOpenSetup(openItemId, plugin.getFocusedFlipItemId());
		}

		int offerType = client.getVarbitValue(VarbitID.GE_NEWOFFER_TYPE);
		if (offerType != 1)
		{
			if (openItemId > 0 && plugin.getAutoRecommendService() != null)
			{
				plugin.getAutoRecommendService().overrideFocusForBuy(openItemId);
			}
			return;
		}

		if (openItemId <= 0)
		{
			return;
		}

		// During queue-driven Exit Trades (breakeven/instant), the flow owns the focus. Scope the
		// prompt to the item actually on the sell screen so working slots out of order never shows a
		// stale queue-pointer item. REGULAR sell-only mode falls through to the normal sell flow.
		if (plugin.getExitTradesController() != null && plugin.getExitTradesController().ownsOverlay())
		{
			plugin.getExitTradesController().onSellScreenOpened(openItemId);
			plugin.maybeRecalc12hSellPrice(openItemId);
			plugin.maybeSuggestV9FirstListing(openItemId);
			plugin.maybeAdvanceV9Ladder(openItemId);
			return;
		}

		grandExchangeTracker.autoFocusOnActiveFlip(openItemId);
		plugin.maybeRecalc12hSellPrice(openItemId);
		plugin.maybeSuggestV9FirstListing(openItemId);
		plugin.maybeAdvanceV9Ladder(openItemId);
	}

	public void onGrandExchangeOfferChanged(GrandExchangeOfferChanged offerEvent)
	{
		if (geOfferDescriptionService != null)
		{
			geOfferDescriptionService.recordBuyLimitWindow(offerEvent.getOffer());
		}
		// Delegated back to the plugin: the body builds GrandExchangeTracker.OfferContext,
		// a package-private nested type, so it stays in the com.flipsmart package.
		plugin.onGrandExchangeOfferChangedHandler(offerEvent);
	}

	public void onVarClientIntChanged(VarClientIntChanged event)
	{
		plugin.onVarClientIntChangedHandler(event);
	}

	public void onWidgetLoaded(WidgetLoaded event)
	{
		if (event.getGroupId() == InterfaceID.GE_HISTORY)
		{
			geHistoryService.onHistoryWidgetLoaded();
		}
		if (event.getGroupId() == InterfaceID.GE_OFFERS && geOfferDescriptionService != null)
		{
			geOfferDescriptionService.onGeOffersWidgetLoaded();
		}
	}

	public void onScriptCallbackEvent(ScriptCallbackEvent event)
	{
		if (geOfferDescriptionService != null)
		{
			geOfferDescriptionService.onScriptCallbackEvent(event);
		}
	}

	public void onBeforeRender(BeforeRender event)
	{
		if (geOfferDescriptionService != null)
		{
			geOfferDescriptionService.onBeforeRender(event);
		}
	}

	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		if (geOfferDescriptionService != null)
		{
			geOfferDescriptionService.onMenuOptionClicked(event);
		}
	}

	public void onPostMenuSort(PostMenuSort event)
	{
		AutoRecommendService auto = plugin.getAutoRecommendService();
		ActionDecision decision = auto == null || !auto.isActive() || client.isMenuOpen() ? null : auto.getLastAppliedDecision();
		String option = swapOption(decision);
		if (option == null)
		{
			return;
		}
		MenuEntry[] entries = client.getMenuEntries();
		int top = entries.length - 1;
		for (int i = 0; i < top; i++)
		{
			MenuEntry entry = entries[i];
			if (entry.getOption().startsWith(option)
				&& GeOfferDescriptionService.slotOf(entry.getParam1()) == decision.getSlot()
				&& client.getGrandExchangeOffers()[decision.getSlot()].getItemId() == decision.getItemId())
			{
				entries[i] = entries[top];
				entries[top] = entry;
				client.setMenuEntries(entries);
				return;
			}
		}
	}

	static String swapOption(ActionDecision decision)
	{
		if (decision == null || decision.getSlot() < 0)
		{
			return null;
		}
		if (decision.getStep() == ActionStep.REPRICE)
		{
			return "Modify";
		}
		return decision.getStep() == ActionStep.CANCEL ? "Abort" : null;
	}
}
