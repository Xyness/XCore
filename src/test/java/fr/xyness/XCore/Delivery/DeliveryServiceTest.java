package fr.xyness.XCore.Delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.Material;
import org.bukkit.UnsafeValues;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import com.zaxxer.hikari.HikariDataSource;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.Economy.Money;
import fr.xyness.XCore.Testing.Fakes;

/** The mailbox (M4): money closed before it is paid, items held before they are given, each once. */
class DeliveryServiceTest {

    @TempDir
    Path folder;

    private SQLiteDataSource sqlite;
    private ExecutorService executor;
    private XCore main;
    private Money money;
    private ItemStack sword;
    private PlayerInventory inventory;
    private Player player;
    private final UUID owner = UUID.fromString("00000000-0000-4000-8000-00000000a11c");
    private final AtomicInteger paid = new AtomicInteger();

    @BeforeEach
    void setUp() {
        sqlite = Fakes.sqlite(folder.resolve("mail.db"));
        HikariDataSource pool = Fakes.pool(sqlite);
        executor = Executors.newFixedThreadPool(2);
        main = Fakes.plugin(Fakes.yaml(""), pool, executor);

        money = mock(Money.class);
        when(money.exists("coins")).thenReturn(true);
        when(money.canonical("coins")).thenReturn("coins");
        when(money.currencies()).thenReturn(List.of("coins"));
        when(money.floor(anyString(), anyDouble())).thenAnswer(invocation ->
                Math.floor((double) invocation.getArgument(1) * 100 + 1e-9) / 100);
        when(money.deposit(any(UUID.class), anyString(), anyDouble())).thenAnswer(invocation -> {
            paid.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        });
        when(main.money()).thenReturn(money);

        // Items: what the server would decode, as a stand-in.
        // Material answers isAir() from the server's registries: a stand-in answers it here.
        Material solid = mock(Material.class);
        when(solid.isAir()).thenReturn(false);
        sword = mock(ItemStack.class);
        when(sword.getType()).thenReturn(solid);
        when(sword.getAmount()).thenReturn(1);
        when(sword.getMaxStackSize()).thenReturn(1);
        when(sword.clone()).thenReturn(sword);
        when(sword.serializeAsBytes()).thenReturn(new byte[]{1, 2, 3});
        UnsafeValues unsafe = mock(UnsafeValues.class);
        when(unsafe.deserializeItem(any(byte[].class))).thenReturn(sword);
        when(Fakes.bukkit().getUnsafe()).thenReturn(unsafe);

        inventory = mock(PlayerInventory.class);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[36]);
        when(inventory.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(owner);
        when(player.isOnline()).thenReturn(true);
        when(player.getInventory()).thenReturn(inventory);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    private int claimedState(long id) throws SQLException {
        try (Connection conn = sqlite.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT claimed FROM xcore_deliveries WHERE id = " + id)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void moneyIsStoredAtPrecisionAndPaidOnce() throws Exception {
        DeliveryService mail = new DeliveryService(main);
        assertTrue(await(mail.sendMoney(owner, "coins", 12.349, "sale", "Test")));
        assertEquals(12.34, await(mail.pending(owner, 10)).get(0).amount(), 1e-9);
        assertEquals(1, await(mail.claim(player)));
        verify(money).deposit(owner, "coins", 12.34);
        assertEquals(0, await(mail.claim(player)), "nothing left to pay");
        assertEquals(0, await(mail.countPending(owner)));
        assertEquals(1, paid.get());
    }

    @Test
    void twoServersClaimingAtOnceHandOverOnce() throws Exception {
        DeliveryService here = new DeliveryService(main);
        DeliveryService there = new DeliveryService(main);
        for (int i = 0; i < 5; i++) await(here.sendMoney(owner, "coins", 1, "sale", "Test"));
        await(here.sendItem(owner, sword, "bought", "Test"));
        CompletableFuture<Integer> a = here.claim(player);
        CompletableFuture<Integer> b = there.claim(player);
        assertEquals(6, await(a) + await(b), "each delivery handed over by exactly one claim");
        assertEquals(5, paid.get());
        verify(inventory, times(1)).addItem(any(ItemStack[].class));
    }

    @Test
    void aFailedDepositReopensTheDelivery() throws Exception {
        when(money.deposit(any(UUID.class), anyString(), anyDouble()))
                .thenReturn(CompletableFuture.completedFuture(false));
        DeliveryService mail = new DeliveryService(main);
        await(mail.sendMoney(owner, "coins", 5, "sale", "Test"));
        assertEquals(0, await(mail.claim(player)));
        assertEquals(1, await(mail.countPending(owner)), "still owed, paid next time");
    }

    @Test
    void lessThanTheCurrencyCountsIsClosedUnpaid() throws Exception {
        DeliveryService mail = new DeliveryService(main);
        Fakes.exec(sqlite, "INSERT INTO xcore_deliveries (player_uuid, kind, currency, amount, created_at, claimed)"
                + " VALUES ('" + owner + "', 'MONEY', 'coins', 0.001, '2026-01-01 00:00:00', 0)");
        assertEquals(0, await(mail.claim(player)));
        verify(money, never()).deposit(any(UUID.class), anyString(), anyDouble());
        assertEquals(0, await(mail.countPending(owner)));
    }

    @Test
    void moneyOfAnEconomyNotHereWaits() throws Exception {
        DeliveryService mail = new DeliveryService(main);
        await(mail.sendMoney(owner, "tokens", 5, "sale", "Test"));
        assertEquals(0, await(mail.claim(player)));
        assertEquals(1, await(mail.countPending(owner)));
    }

    @Test
    void anItemThatFitsIsGivenAndClosed() throws Exception {
        DeliveryService mail = new DeliveryService(main);
        await(mail.sendItem(owner, sword, "bought", "Test"));
        long id = await(mail.pending(owner, 1)).get(0).id();
        assertEquals(1, await(mail.claim(player)));
        verify(inventory).addItem(any(ItemStack[].class));
        assertEquals(1, claimedState(id));
    }

    @Test
    void anItemThatDoesNotFitGoesBackToPending() throws Exception {
        ItemStack[] full = new ItemStack[36];
        ItemStack other = mock(ItemStack.class);
        Material stone = mock(Material.class);
        when(stone.isAir()).thenReturn(false);
        when(other.getType()).thenReturn(stone);
        java.util.Arrays.fill(full, other);
        when(inventory.getStorageContents()).thenReturn(full);
        DeliveryService mail = new DeliveryService(main);
        await(mail.sendItem(owner, sword, "bought", "Test"));
        long id = await(mail.pending(owner, 1)).get(0).id();
        assertEquals(0, await(mail.claim(player)));
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertEquals(0, claimedState(id));
    }

    @Test
    void anItemForAPlayerWhoLeftGoesBackToPending() throws Exception {
        when(player.isOnline()).thenReturn(false);
        DeliveryService mail = new DeliveryService(main);
        await(mail.sendItem(owner, sword, "bought", "Test"));
        long id = await(mail.pending(owner, 1)).get(0).id();
        assertEquals(0, await(mail.claim(player)));
        assertEquals(0, claimedState(id));
    }

    @Test
    void itemsHeldWhenAServerStoppedAreReportedAndNeverGivenAgain() throws Exception {
        new DeliveryService(main);
        Fakes.exec(sqlite, "INSERT INTO xcore_deliveries (player_uuid, kind, item, amount, created_at, claimed)"
                + " VALUES ('" + owner + "', 'ITEM', 'AQID', 0, '2026-01-01 00:00:00', 2)");
        DeliveryService restarted = new DeliveryService(main);
        verify(main.logger()).sendWarning(contains("claimed = 2"));
        assertEquals(0, await(restarted.claim(player)));
        verify(inventory, never()).addItem(any(ItemStack[].class));
        assertEquals(2, claimedState(1));
    }

    @Test
    void unclaimedDeliveriesFollowANewUuid() throws Exception {
        DeliveryService mail = new DeliveryService(main);
        UUID next = UUID.fromString("00000000-0000-4000-8000-00000000beef");
        await(mail.sendMoney(owner, "coins", 3, "sale", "Test"));
        assertEquals(1, await(mail.moveUnclaimed(owner, next)));
        assertEquals(0, await(mail.countPending(owner)));
        assertEquals(1, await(mail.countPending(next)));
        assertFalse(await(mail.pending(next, 5)).isEmpty());
    }
}
