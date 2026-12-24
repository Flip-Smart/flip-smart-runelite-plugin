package com.flipsmart;

import static org.junit.Assert.assertNull;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.EnumComposition;
import net.runelite.api.EnumID;
import net.runelite.api.GrandExchangeOffer;
import com.flipsmart.api.dto.Dtos.BankItem;
import com.flipsmart.api.dto.Dtos.BankItemId;
import com.flipsmart.api.dto.Dtos.BankSnapshotResponse;
import com.flipsmart.api.dto.Dtos.BankSnapshotResult;
import net.runelite.api.Client;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.game.ItemManager;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BankSnapshotServiceTest
{
	private static final String RSN = "Zezima";

	private PlayerSession session;
	private FlipSmartApiClient apiClient;
	private ChatMessageManager chatMessageManager;
	private Client client;
	private ItemManager itemManager;
	private ItemContainer bank;
	private BankSnapshotService service;

	@Before
	public void setUp()
	{
		session = new PlayerSession();
		apiClient = mock(FlipSmartApiClient.class);
		client = mock(Client.class);
		ClientThread clientThread = mock(ClientThread.class);
		itemManager = mock(ItemManager.class);
		when(itemManager.canonicalize(anyInt())).thenAnswer(inv -> inv.getArgument(0));
		ItemComposition realItem = mock(ItemComposition.class);
		when(realItem.getPlaceholderTemplateId()).thenReturn(-1);
		when(itemManager.getItemComposition(anyInt())).thenReturn(realItem);
		chatMessageManager = mock(ChatMessageManager.class);

		doAnswer(inv -> {
			Runnable r = inv.getArgument(0);
			r.run();
			return null;
		}).when(clientThread).invokeLater(any(Runnable.class));

		when(apiClient.isAuthenticated()).thenReturn(true);

		// Bank containing a coins stack only — avoids tradeable/price lookups.
		bank = mock(ItemContainer.class);
		when(bank.getItems()).thenReturn(new Item[]{new Item(995, 25_000)});
		when(client.getItemContainer(InventoryID.BANK)).thenReturn(bank);

		EnumComposition none = enumOf();
		when(client.getEnum(anyInt())).thenReturn(none);

		service = new BankSnapshotService(session, apiClient, client, clientThread, itemManager, chatMessageManager);
	}

	private void stubCreate(CompletableFuture<BankSnapshotResult> future)
	{
		when(apiClient.createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong()))
			.thenReturn(future);
	}

	private BankSnapshotResult successResult()
	{
		BankSnapshotResponse response = mock(BankSnapshotResponse.class);
		when(response.getTotalWealth()).thenReturn(1_000_000L);
		when(response.getItemCount()).thenReturn(1);
		return BankSnapshotResult.success(response);
	}

	private void fakeElapsed(long elapsedMs)
	{
		session.setLastBankSnapshotAttempt(System.currentTimeMillis() - elapsedMs);
	}

	@Test
	public void successUploadsInSingleCallAndPostsChat()
	{
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
		verify(chatMessageManager, times(1)).queue(any());
		assertFalse(session.isBankSnapshotInProgress());
	}

	@Test
	public void cooldownBlocksImmediateRetryAfterSuccess()
	{
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	@Test
	public void failureKeepsCooldownNoImmediateRetry()
	{
		stubCreate(CompletableFuture.completedFuture(BankSnapshotResult.failure()));

		service.onBankContainerChanged(RSN);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
		assertFalse(session.isBankSnapshotInProgress());
	}

	@Test
	public void failureRetriesAfterStandardCooldownElapses()
	{
		stubCreate(CompletableFuture.completedFuture(BankSnapshotResult.failure()));

		service.onBankContainerChanged(RSN);
		fakeElapsed(90_000);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(2)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	@Test
	public void transportExceptionKeepsCooldownNoImmediateRetry()
	{
		CompletableFuture<BankSnapshotResult> failed = new CompletableFuture<>();
		failed.completeExceptionally(new RuntimeException("boom"));
		stubCreate(failed);

		service.onBankContainerChanged(RSN);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
		assertFalse(session.isBankSnapshotInProgress());
	}

	@Test
	public void rateLimitedIsSilentAndBacksOffLongerThanStandardCooldown()
	{
		stubCreate(CompletableFuture.completedFuture(BankSnapshotResult.rateLimitedResult()));

		service.onBankContainerChanged(RSN);
		verify(chatMessageManager, never()).queue(any());
		assertFalse(session.isBankSnapshotInProgress());

		// Standard cooldown has elapsed, but the server said no — stay backed off.
		fakeElapsed(90_000);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	@Test
	public void successBacksOffLongerThanStandardCooldown()
	{
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);
		fakeElapsed(90_000);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	@Test
	public void skipsWhenNotAuthenticated()
	{
		when(apiClient.isAuthenticated()).thenReturn(false);
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);

		verify(apiClient, never()).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	private static final int BANDOS_GODSWORD_OR = 20370;
	private static final int AVERNIC_DEFENDER = 22322;
	private static final int AVERNIC_TREADS_MAX = 31097;
	private static final int RUNE_PLATEBODY = 1127;
	private static final int RUNE_PLATEBODY_NOTED = 1128;

	@SuppressWarnings("unchecked")
	private List<BankItem> sentBankItems()
	{
		ArgumentCaptor<List<BankItem>> captor = ArgumentCaptor.forClass(List.class);
		verify(apiClient).createBankSnapshotAsync(anyString(), captor.capture(), anyList(), anyList(), anyLong());
		return captor.getValue();
	}

	@Test
	public void untradeableBankItemsAreSentForTheApiToValue()
	{
		when(bank.getItems()).thenReturn(new Item[]{
			new Item(995, 25_000), new Item(BANDOS_GODSWORD_OR, 1), new Item(AVERNIC_DEFENDER, 1), new Item(-1, 0),
		});
		when(itemManager.getItemPrice(995)).thenReturn(1L);
		when(itemManager.getItemPrice(BANDOS_GODSWORD_OR)).thenReturn(22_000_000L);
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);

		List<BankItem> sent = sentBankItems();
		assertEquals(List.of(995, BANDOS_GODSWORD_OR, AVERNIC_DEFENDER), sent.stream().map(i -> i.itemId).collect(Collectors.toList()));
		assertEquals(List.of(1L, 22_000_000L, 0L), sent.stream().map(i -> i.valuePerItem).collect(Collectors.toList()));
	}

	@Test
	@SuppressWarnings("unchecked")
	public void inventoryAndGearSendUntradeablesAndCanonicalIds()
	{
		ItemContainer inventory = mock(ItemContainer.class);
		when(inventory.getItems()).thenReturn(new Item[]{new Item(RUNE_PLATEBODY_NOTED, 50)});
		when(client.getItemContainer(InventoryID.INVENTORY)).thenReturn(inventory);
		ItemContainer equipment = mock(ItemContainer.class);
		when(equipment.getItems()).thenReturn(new Item[]{new Item(AVERNIC_TREADS_MAX, 1)});
		when(client.getItemContainer(InventoryID.EQUIPMENT)).thenReturn(equipment);
		when(itemManager.canonicalize(RUNE_PLATEBODY_NOTED)).thenReturn(RUNE_PLATEBODY);
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);

		ArgumentCaptor<List<BankItemId>> inv = ArgumentCaptor.forClass(List.class);
		ArgumentCaptor<List<BankItemId>> gear = ArgumentCaptor.forClass(List.class);
		verify(apiClient).createBankSnapshotAsync(anyString(), anyList(), inv.capture(), gear.capture(), anyLong());
		assertEquals(RUNE_PLATEBODY, inv.getValue().get(0).itemId);
		assertEquals(50, inv.getValue().get(0).quantity);
		assertEquals(AVERNIC_TREADS_MAX, gear.getValue().get(0).itemId);
	}

	private static final int TWISTED_BOW = 20997;
	private static final int TWISTED_BOW_PLACEHOLDER = 21000;
	private static final int PLACEHOLDER_TEMPLATE = 14401;

	@Test
	public void bankPlaceholdersAreNeverSent()
	{
		ItemComposition placeholder = mock(ItemComposition.class);
		when(placeholder.getPlaceholderTemplateId()).thenReturn(PLACEHOLDER_TEMPLATE);
		when(itemManager.getItemComposition(TWISTED_BOW_PLACEHOLDER)).thenReturn(placeholder);
		when(itemManager.canonicalize(TWISTED_BOW_PLACEHOLDER)).thenReturn(TWISTED_BOW);
		when(bank.getItems()).thenReturn(new Item[]{
			new Item(995, 25_000), new Item(TWISTED_BOW_PLACEHOLDER, 1), new Item(RUNE_PLATEBODY, 3),
		});
		stubCreate(CompletableFuture.completedFuture(successResult()));

		service.onBankContainerChanged(RSN);

		List<BankItem> sent = sentBankItems();
		assertEquals(List.of(995, RUNE_PLATEBODY), sent.stream().map(i -> i.itemId).collect(Collectors.toList()));
		assertEquals(List.of(25_000, 3), sent.stream().map(i -> i.quantity).collect(Collectors.toList()));
	}

	@Test
	public void aHardcoreBankIsSentSoHardcoreKeepsItsOwnWealthHistory()
	{
		// The request's world header files it under Hardcore; the API keeps it apart from main.
		stubCreate(CompletableFuture.completedFuture(successResult()));
		session.setHardcoreWorld(true);

		service.onBankContainerChanged(RSN);

		verify(apiClient, times(1)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	@Test
	public void aHardcoreGeOfferIsValuedAtTheHardcorePriceNotRuneLitesMainPrice()
	{
		stubCreate(CompletableFuture.completedFuture(successResult()));
		session.setHardcoreWorld(true);
		net.runelite.api.GrandExchangeOffer offer = mock(net.runelite.api.GrandExchangeOffer.class);
		when(offer.getState()).thenReturn(net.runelite.api.GrandExchangeOfferState.BUYING);
		when(offer.getItemId()).thenReturn(4151);
		when(offer.getPrice()).thenReturn(100L);
		when(offer.getTotalQuantity()).thenReturn(10);
		when(offer.getQuantitySold()).thenReturn(10);
		when(client.getGrandExchangeOffers()).thenReturn(new net.runelite.api.GrandExchangeOffer[]{offer});
		when(itemManager.getItemPrice(4151)).thenReturn(1_000L);
		when(apiClient.getLastKnownWikiPrice(4151)).thenReturn(new com.flipsmart.api.dto.Dtos.WikiPrice(60, 50));

		service.onBankContainerChanged(RSN);

		verify(apiClient).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.eq(500L));
	}

	@Test
	public void eachWorldHasItsOwnSnapshotCooldown()
	{
		stubCreate(CompletableFuture.completedFuture(successResult()));
		service.onBankContainerChanged(RSN);

		session.setHardcoreWorld(true);
		service.onBankContainerChanged(RSN);

		verify(apiClient, times(2)).createBankSnapshotAsync(anyString(), anyList(), anyList(), anyList(), anyLong());
	}

	private static EnumComposition enumOf(int... values)
	{
		EnumComposition e = mock(EnumComposition.class);
		when(e.getIntVals()).thenReturn(values);
		return e;
	}

	@Test
	public void potionsTheBankCanStoreAsDosesAreNeverReportedMissing()
	{
		ItemContainer inventory = holding();
		when(client.getItemContainer(InventoryID.INVENTORY)).thenReturn(inventory);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		EnumComposition potions = enumOf(900);
		EnumComposition prayer = enumOf(143, 141, 139, 2434);
		when(client.getEnum(EnumID.POTIONSTORE_POTIONS)).thenReturn(potions);
		when(client.getEnum(900)).thenReturn(prayer);

		assertEquals(Long.MAX_VALUE, (long) service.visibleQuantities().get(2434));
	}

	private static ItemContainer holding(Item... items)
	{
		ItemContainer c = mock(ItemContainer.class);
		when(c.getItems()).thenReturn(items);
		return c;
	}

	private static GrandExchangeOffer offer(GrandExchangeOfferState state, int filled, int total)
	{
		GrandExchangeOffer o = mock(GrandExchangeOffer.class);
		when(o.getState()).thenReturn(state);
		when(o.getItemId()).thenReturn(4151);
		when(o.getQuantitySold()).thenReturn(filled);
		when(o.getTotalQuantity()).thenReturn(total);
		return o;
	}

	@Test
	public void visibleQuantitiesAddsUpEverywhereAnItemCanBe()
	{
		ItemContainer bankOf = holding(new Item(4151, 1));
		ItemContainer inventory = holding(new Item(4152, 10));
		ItemContainer gear = holding(new Item(4151, 100));
		GrandExchangeOffer buy = offer(GrandExchangeOfferState.BUYING, 1_000, 9_000);
		GrandExchangeOffer sell = offer(GrandExchangeOfferState.CANCELLED_SELL, 5_000, 25_000);
		when(client.getItemContainer(InventoryID.BANK)).thenReturn(bankOf);
		when(client.getItemContainer(InventoryID.INVENTORY)).thenReturn(inventory);
		when(client.getItemContainer(InventoryID.EQUIPMENT)).thenReturn(gear);
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[]{buy, null, sell});
		when(itemManager.canonicalize(4152)).thenReturn(4151);

		assertEquals(21_111L, (long) service.visibleQuantities().get(4151));
	}

	@Test
	public void visibleQuantitiesIsUnknownWhenASourceCannotBeRead()
	{
		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		assertNull("no inventory", service.visibleQuantities());

		ItemContainer inventory = holding();
		when(client.getItemContainer(InventoryID.INVENTORY)).thenReturn(inventory);
		assertEquals(25_000L, (long) service.visibleQuantities().get(995));

		when(client.getGrandExchangeOffers()).thenReturn(null);
		assertNull("no GE slots", service.visibleQuantities());

		when(client.getGrandExchangeOffers()).thenReturn(new GrandExchangeOffer[0]);
		when(client.getItemContainer(InventoryID.BANK)).thenReturn(null);
		assertNull("no bank", service.visibleQuantities());
	}
}
