package fr.xyness.XCore.Economy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.zaxxer.hikari.HikariDataSource;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.API.DatabaseType;
import fr.xyness.XCore.API.XCoreApi;
import fr.xyness.XCore.API.XCoreApiProvider;
import fr.xyness.XCore.Cache.PlayerCache;
import fr.xyness.XCore.Testing.Fakes;

/**
 * The balances on a real SQLite table: guarded withdrawals, precision, the cap, transfers in one
 * transaction (M14), interest, and what a server thread is answered for an unknown balance (M6).
 */
class CoinsManagerTest {

    private static final String CONFIG = """
            economy:
              currencies:
                coins:
                  symbol: "$"
                  decimals: 2
                  starting-balance: 0
                  vault: true
                gems:
                  symbol: "G"
                  decimals: 0
                  starting-balance: 5
                  max-balance: 1000
            """;

    @TempDir
    Path folder;

    private javax.sql.DataSource sqlite;
    private ExecutorService executor;
    private CoinsManager coins;

    private final UUID alice = UUID.fromString("00000000-0000-4000-8000-00000000a11c");
    private final UUID bob = UUID.fromString("00000000-0000-4000-8000-000000000b0b");
    private final UUID nobody = UUID.fromString("00000000-0000-4000-8000-0000000dead0");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        when(Fakes.bukkit().isPrimaryThread()).thenReturn(false);
        sqlite = database();
        Fakes.exec(sqlite, "CREATE TABLE players (server_uuid VARCHAR(36) PRIMARY KEY, player_name VARCHAR(16),"
                + " coins DOUBLE DEFAULT 0, gems DOUBLE DEFAULT 5)");
        insert(alice, "Alice", 100, 5);
        insert(bob, "Bob", 0, 990);

        HikariDataSource pool = Fakes.pool(sqlite);
        // Two threads, as XCore's database pool on SQLite.
        executor = Executors.newFixedThreadPool(2);
        XCore plugin = Fakes.plugin(Fakes.yaml(CONFIG), pool, executor);
        when(plugin.playerCache()).thenReturn(mock(PlayerCache.class));

        XCoreApi api = mock(XCoreApi.class);
        when(api.getDataSource()).thenReturn(pool);
        when(api.getDatabaseType()).thenReturn(type());
        when(plugin.getDatabaseType()).thenReturn(type());
        when(api.getPlayer(any(UUID.class))).thenReturn(Optional.empty());
        when(api.getPlayerAsync(any(UUID.class))).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        XCoreApiProvider.unregister();
        XCoreApiProvider.register(api);

        coins = new CoinsManager(plugin);
    }

    /** The database the balances live in: an SQLite file here, MariaDB/MySQL in the subclass. */
    javax.sql.DataSource database() throws Exception {
        return Fakes.sqlite(folder.resolve("eco.db"));
    }

    DatabaseType type() {
        return DatabaseType.SQLITE;
    }

    @AfterEach
    void tearDown() {
        if (executor != null) executor.shutdownNow();
        XCoreApiProvider.unregister();
    }

    private void insert(UUID id, String name, double coinsValue, double gemsValue) throws SQLException {
        try (Connection conn = sqlite.getConnection();
             PreparedStatement ps = conn.prepareStatement("INSERT INTO players VALUES (?, ?, ?, ?)")) {
            ps.setString(1, id.toString());
            ps.setString(2, name);
            ps.setDouble(3, coinsValue);
            ps.setDouble(4, gemsValue);
            ps.executeUpdate();
        }
    }

    private double stored(UUID id, String column) throws SQLException {
        try (Connection conn = sqlite.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT " + column + " FROM players WHERE server_uuid = ?")) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getDouble(1);
            }
        }
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    @Test
    void concurrentWithdrawalsNeverOverdraw() throws Exception {
        List<CompletableFuture<Boolean>> takes = new ArrayList<>();
        for (int i = 0; i < 30; i++) takes.add(coins.withdraw(alice, "coins", 10));
        int taken = 0;
        for (CompletableFuture<Boolean> take : takes) if (await(take)) taken++;
        assertEquals(10, taken, "only what the balance holds");
        assertEquals(0.0, stored(alice, "coins"), 0.0);
    }

    @Test
    void refusalsAndUnknownRowsAreTold() throws Exception {
        assertFalse(await(coins.withdraw(alice, "coins", 100.01)));
        assertEquals(100.0, stored(alice, "coins"), 0.0);
        assertEquals(MoneyResult.FAILED, await(coins.withdrawResult(alice, "coins", 500)));
        assertEquals(MoneyResult.FAILED, await(coins.depositResult(nobody, "coins", 5)), "no row, nothing credited");
        assertEquals(MoneyResult.SUCCESS, await(coins.withdrawResult(alice, "coins", 40)));
        assertEquals(60.0, stored(alice, "coins"), 0.0);
        assertNull(await(coins.deposit(alice, "nope", 5)), "unknown currency");
    }

    @Test
    void amountsGoDownToThePrecision() throws Exception {
        assertEquals(100.01, await(coins.deposit(alice, "coins", 0.015)), 1e-9);
        assertEquals(0.01, coins.amountOf("coins", 0.019), 1e-9);
        assertEquals(0.0, coins.amountOf("coins", 0.004), 0.0);
        assertNull(await(coins.deposit(alice, "gems", 0.5)), "less than the currency counts is refused");
        assertFalse(await(coins.withdraw(alice, "coins", 0.004)));
        assertEquals(5.0, stored(alice, "gems"), 0.0);
    }

    @Test
    void theCapTrimsAndOffersTheSurplus() throws Exception {
        Map<UUID, Double> absorbed = new ConcurrentHashMap<>();
        coins.setOverflowHandler((player, currency, surplus) -> absorbed.merge(player, surplus, Double::sum));
        assertEquals(1000.0, await(coins.deposit(bob, "gems", 25)), 0.0);
        assertEquals(1000.0, stored(bob, "gems"), 0.0);
        assertEquals(Map.of(bob, 15.0), absorbed);
    }

    @Test
    void transfersAreAllOrNothing() throws Exception {
        assertEquals(CoinsManager.TransferResult.DONE, await(coins.transfer(alice, "coins", 30, bob, "coins", 30)));
        assertEquals(70.0, stored(alice, "coins"), 0.0);
        assertEquals(30.0, stored(bob, "coins"), 0.0);

        assertEquals(CoinsManager.TransferResult.INSUFFICIENT_FUNDS,
                await(coins.transfer(alice, "coins", 70.01, bob, "coins", 70.01)));
        assertEquals(CoinsManager.TransferResult.FAILED,
                await(coins.transfer(alice, "coins", 10, nobody, "coins", 10)), "no payee row");
        assertEquals(70.0, stored(alice, "coins"), 0.0, "the payer's withdrawal was rolled back");

        // An exchange: coins into gems on the same player, under the gems cap.
        assertEquals(CoinsManager.TransferResult.DONE, await(coins.transfer(alice, "coins", 10, alice, "gems", 20)));
        assertEquals(60.0, stored(alice, "coins"), 0.0);
        assertEquals(25.0, stored(alice, "gems"), 0.0);
    }

    @Test
    void oppositeTransfersNeitherDeadlockNorLoseMoney() throws Exception {
        List<CompletableFuture<CoinsManager.TransferResult>> moves = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            moves.add(coins.transfer(alice, "coins", 1, bob, "coins", 1));
            moves.add(coins.transfer(bob, "coins", 1, alice, "coins", 1));
        }
        for (var move : moves) await(move);
        assertEquals(100.0, stored(alice, "coins") + stored(bob, "coins"), 1e-9);
    }

    @Test
    void interestIsAnAmountAtPrecision() throws Exception {
        Fakes.exec(sqlite, "UPDATE players SET coins = 100.555 WHERE server_uuid = '" + alice + "'");
        Map<UUID, CoinsManager.Credit> credits = await(coins.creditInterest(List.of(alice, bob), "coins", 0.1));
        // 100.55 counts (100.555 is off precision), 10% of it is 10.055, credited as 10.05.
        assertEquals(10.05, credits.get(alice).amount(), 1e-9);
        assertEquals(110.60, stored(alice, "coins"), 1e-9);
        assertFalse(credits.containsKey(bob), "no interest on an empty balance");

        Map<UUID, CoinsManager.Credit> capped = await(coins.creditInterest(List.of(bob), "gems", 0.5));
        assertEquals(1000.0, capped.get(bob).balance(), 0.0);
    }

    @Test
    void removeBalanceEmptiesWhatFallsShort() throws Exception {
        await(coins.removeBalance(alice, "coins", 150));
        assertEquals(0.0, stored(alice, "coins"), 0.0);
    }

    @Test
    void topRanksEveryRow() throws Exception {
        List<CoinsManager.TopEntry> top = await(coins.top("gems", 10));
        assertEquals(List.of(bob, alice), top.stream().map(CoinsManager.TopEntry::playerId).toList());
    }

    @Test
    void offTheServerThreadAnUnknownBalanceIsRead() {
        assertEquals(100.0, coins.getBalance(alice, "coins"), 0.0);
        assertEquals(5.0, coins.getBalance(nobody, "gems"), 0.0, "no row: the starting balance");
        assertEquals(0, coins.stats().unknownBalancesOnTick());
    }

    @Test
    void onTheServerThreadAnUnknownBalanceIsZeroThenCounted() throws Exception {
        // M6: never the database on a tick thread. An unknown balance reads 0 (has() refuses), is
        // counted for /xcore diag, and is read in the background for the next call.
        when(Fakes.bukkit().isPrimaryThread()).thenReturn(true);
        // The database pool held up, so the background read cannot land between the calls.
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 2; i++) executor.execute(() -> {
            try { gate.await(); } catch (InterruptedException ignored) { }
        });
        assertEquals(0.0, coins.getBalance(alice, "coins"), 0.0);
        assertFalse(coins.has(alice, "coins", 1));
        assertEquals(2, coins.stats().unknownBalancesOnTick());
        gate.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (coins.getBalance(alice, "coins") != 100.0 && System.nanoTime() < deadline) Thread.sleep(20);
        assertEquals(100.0, coins.getBalance(alice, "coins"), 0.0, "known once the background read is back");
        assertTrue(coins.has(alice, "coins", 100));
    }
}
