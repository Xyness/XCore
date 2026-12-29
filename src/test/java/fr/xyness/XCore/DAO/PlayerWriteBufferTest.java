package fr.xyness.XCore.DAO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import com.zaxxer.hikari.HikariDataSource;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.Testing.Fakes;

/** The column write buffer (M17): coalescing, one statement per player, failures kept for the next flush. */
class PlayerWriteBufferTest {

    @TempDir
    Path folder;

    private static final String P1 = "00000000-0000-4000-8000-000000000001";
    private static final String P2 = "00000000-0000-4000-8000-000000000002";

    private SQLiteDataSource sqlite;
    private HikariDataSource pool;
    private final AtomicBoolean down = new AtomicBoolean();
    private ExecutorService executor;
    private XCore main;
    private final List<List<String>> flushed = new CopyOnWriteArrayList<>();
    private PlayerWriteBuffer buffer;

    @BeforeEach
    void setUp() throws Exception {
        sqlite = Fakes.sqlite(folder.resolve("buffer.db"));
        Fakes.exec(sqlite,
                "CREATE TABLE players (server_uuid TEXT PRIMARY KEY, a TEXT, b INTEGER)",
                "INSERT INTO players VALUES ('" + P1 + "', NULL, 0)",
                "INSERT INTO players VALUES ('" + P2 + "', NULL, 0)");
        pool = Fakes.pool(sqlite);
        when(pool.getConnection()).thenAnswer(invocation -> {
            if (down.get()) throw new SQLException("database down");
            return sqlite.getConnection();
        });
        executor = Executors.newFixedThreadPool(2);
        main = Fakes.plugin(Fakes.yaml(""), pool, executor);
        buffer = new PlayerWriteBuffer(main, executor, flushed::add);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private Object column(String uuid, String column) throws SQLException {
        try (Connection conn = sqlite.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + column + " FROM players WHERE server_uuid = '" + uuid + "'")) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private void flushAndWait() {
        buffer.flush();
        buffer.awaitFlushes(10);
    }

    @Test
    void laterValuesWinAndOnePlayerTakesOneStatement() throws Exception {
        CompletableFuture<Void> first = buffer.queue(P1, "a", "old");
        CompletableFuture<Void> second = buffer.queue(P1, "a", "new");
        CompletableFuture<Void> third = buffer.queue(P1, Map.of("b", 7));
        assertEquals(1, buffer.pendingPlayers());
        flushAndWait();
        CompletableFuture.allOf(first, second, third).get(5, TimeUnit.SECONDS);
        assertEquals("new", column(P1, "a"));
        assertEquals(7, ((Number) column(P1, "b")).intValue());
        assertEquals(1, buffer.getStatementCount());
        assertEquals(2, buffer.getColumnsWritten());
        assertEquals(List.of(List.of(P1)), flushed);
        assertEquals(0, buffer.pendingPlayers());
    }

    @Test
    void aFailedFlushKeepsTheValuesAndANewerOneWins() throws Exception {
        down.set(true);
        CompletableFuture<Void> old = buffer.queue(P1, "a", "old");
        flushAndWait();
        assertFalse(old.isDone(), "still waiting: the value went back to the buffer");
        assertEquals(1, buffer.pendingPlayers());

        CompletableFuture<Void> newer = buffer.queue(P1, "a", "new");
        down.set(false);
        flushAndWait();
        CompletableFuture.allOf(old, newer).get(5, TimeUnit.SECONDS);
        assertEquals("new", column(P1, "a"), "the value set after the failure is the one written");
        verify(main.logger(), atLeastOnce()).sendError(contains("Failed to write buffered player columns"));
    }

    @Test
    void onePlayersFailureLeavesTheOthersWritten() throws Exception {
        CompletableFuture<Void> broken = buffer.queue(P1, "no_such_column", "x");
        CompletableFuture<Void> fine = buffer.queue(P2, "a", "ok");
        flushAndWait();
        fine.get(5, TimeUnit.SECONDS);
        assertEquals("ok", column(P2, "a"));
        assertFalse(broken.isDone());
        assertEquals(1, buffer.pendingPlayers(), "the failed player waits for the next flush");
        assertEquals(List.of(List.of(P2)), flushed);
    }

    @Test
    void valuesAreGivenUpAfterTheLastAttempt() {
        down.set(true);
        CompletableFuture<Void> lost = buffer.queue(P1, "a", "x");
        for (int i = 0; i < PlayerWriteBuffer.MAX_ATTEMPTS; i++) flushAndWait();
        assertTrue(lost.isDone());
        assertThrows(ExecutionException.class, () -> lost.get(1, TimeUnit.SECONDS));
        assertEquals(0, buffer.pendingPlayers());
        verify(main.logger()).sendError(contains("Gave up writing"));
    }

    @Test
    void whatIsLeftAtShutdownIsListed() {
        down.set(true);
        buffer.queue(P1, "a", "x");
        flushAndWait();
        buffer.reportUnwritten();
        verify(main.logger()).sendError(contains("Not written at shutdown for " + P1));
    }

    @Test
    void aMissingRowCompletesWithoutBeingAnnounced() throws Exception {
        CompletableFuture<Void> write = buffer.queue("00000000-0000-4000-8000-00000000dead", "a", "x");
        flushAndWait();
        write.get(5, TimeUnit.SECONDS);
        assertTrue(flushed.isEmpty());
    }

    @Test
    void writeThroughColumnsIgnoreCase() {
        buffer.writeThrough("Coins");
        assertTrue(buffer.isWriteThrough("coins"));
        assertTrue(buffer.isWriteThrough("COINS"));
        assertFalse(buffer.isWriteThrough("gems"));
        assertFalse(buffer.isWriteThrough(null));
        verify(main.logger(), org.mockito.Mockito.never()).sendError(anyString());
    }
}
