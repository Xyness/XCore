package fr.xyness.XCore.DAO;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import fr.xyness.XCore.XCore;

/**
 * Collects column writes and sends them to the database in one statement per player, on a timer.
 *
 * <p>Without this, setting five values on a player costs five UPDATEs, five borrowed connections
 * and five round trips. The caller's future still completes only once the row is written. Later
 * writes to the same column replace earlier ones.</p>
 *
 * <p>Anything still buffered is written on quit and on shutdown.</p>
 */
public class PlayerWriteBuffer {

    /** Pending column values per player, plus the futures waiting on them. */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /**
     * Columns that must never wait in the buffer. Balances are the case this exists for: they are
     * also updated with arithmetic done in the database, and a buffered {@code SET col = ?} landing
     * afterwards would undo a purchase that already went through.
     */
    private final java.util.Set<String> immediate = ConcurrentHashMap.newKeySet();

    private final XCore main;
    private final ExecutorService executor;

    /** Told which players were written, once the database has them. */
    private final Consumer<List<String>> onFlushed;

    /** Rows written since startup, and the statements it took. */
    private final java.util.concurrent.atomic.LongAdder columnsWritten = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder statements = new java.util.concurrent.atomic.LongAdder();

    /**
     * @param main      The plugin, for the data source and the log.
     * @param executor  The database executor.
     * @param onFlushed Called with the UUIDs whose row was just updated.
     */
    public PlayerWriteBuffer(XCore main, ExecutorService executor, Consumer<List<String>> onFlushed) {
        this.main = main;
        this.executor = executor;
        this.onFlushed = onFlushed;
    }

    /** One player's unwritten columns. */
    private static final class Pending {
        final Map<String, Object> columns = new LinkedHashMap<>();
        final List<CompletableFuture<Void>> waiting = new ArrayList<>();
        /** Failed writes of these values so far. */
        int attempts;
    }

    /** How many times a write that failed is tried again before its values are given up. */
    static final int MAX_ATTEMPTS = 10;

    /**
     * Declares a column that must be written as soon as it is set.
     *
     * @param column The column name, lower case.
     */
    public void writeThrough(String column) {
        if (column != null) immediate.add(column.toLowerCase());
    }

    /**
     * @param column The column name.
     * @return Whether that column skips the buffer.
     */
    public boolean isWriteThrough(String column) {
        return column != null && immediate.contains(column.toLowerCase());
    }

    /**
     * Queues one column value.
     *
     * @param serverUuid The player's server UUID.
     * @param column     The column name. Must already be validated by the caller.
     * @param value      The value to store.
     * @return A future completing once the value is in the database.
     */
    public CompletableFuture<Void> queue(String serverUuid, String column, Object value) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        pending.compute(serverUuid, (uuid, current) -> {
            Pending slot = current == null ? new Pending() : current;
            synchronized (slot) {
                slot.columns.put(column, value);
                slot.waiting.add(future);
            }
            return slot;
        });
        return future;
    }

    /**
     * Queues several columns at once.
     *
     * @param serverUuid The player's server UUID.
     * @param values     The column values.
     * @return A future completing once they are in the database.
     */
    public CompletableFuture<Void> queue(String serverUuid, Map<String, Object> values) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        if (values == null || values.isEmpty()) {
            future.complete(null);
            return future;
        }
        pending.compute(serverUuid, (uuid, current) -> {
            Pending slot = current == null ? new Pending() : current;
            synchronized (slot) {
                slot.columns.putAll(values);
                slot.waiting.add(future);
            }
            return slot;
        });
        return future;
    }

    /** Writes everything that is waiting. Called on a timer. */
    public void flush() {
        if (pending.isEmpty()) return;
        List<String> uuids = new ArrayList<>(pending.keySet());
        flush(uuids);
    }

    /**
     * Writes one player's pending columns immediately.
     *
     * @param serverUuid The player's server UUID.
     */
    public void flushPlayer(String serverUuid) {
        if (!pending.containsKey(serverUuid)) return;
        flush(List.of(serverUuid));
    }

    /** @return How many players have unwritten columns right now. */
    public int pendingPlayers() {
        return pending.size();
    }

    /** @return How many column values have been written since startup. */
    public long getColumnsWritten() {
        return columnsWritten.sum();
    }

    /** @return How many UPDATE statements that took. */
    public long getStatementCount() {
        return statements.sum();
    }

    /**
     * Writes the given players, on the database executor.
     *
     * <p>Each player is removed from the map before its statement is built, so a write arriving
     * meanwhile lands in a fresh slot and is picked up by the next flush rather than being lost.</p>
     */
    private void flush(List<String> uuids) {
        Map<String, Pending> batch = new LinkedHashMap<>();
        for (String uuid : uuids) {
            Pending slot = pending.remove(uuid);
            if (slot != null) batch.put(uuid, slot);
        }
        if (batch.isEmpty()) return;

        Runnable write = () -> {
            List<String> written = new ArrayList<>(batch.size());
            SQLException firstFailure = null;
            try (Connection conn = main.getDataSource().getConnection()) {
                for (Map.Entry<String, Pending> entry : batch.entrySet()) {
                    Pending slot = entry.getValue();
                    Map<String, Object> columns;
                    List<CompletableFuture<Void>> waiting;
                    synchronized (slot) {
                        columns = new LinkedHashMap<>(slot.columns);
                        waiting = new ArrayList<>(slot.waiting);
                    }
                    if (columns.isEmpty()) continue;

                    StringBuilder sql = new StringBuilder("UPDATE players SET ");
                    boolean first = true;
                    for (String column : columns.keySet()) {
                        if (!first) sql.append(", ");
                        sql.append(column).append(" = ?");
                        first = false;
                    }
                    sql.append(" WHERE server_uuid = ?");

                    // One player's statement failing fails that player only: the whole batch used to go with it,
                    // everyone else's buffered columns included.
                    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                        int index = 1;
                        for (Object value : columns.values()) ps.setObject(index++, value);
                        ps.setString(index, entry.getKey());
                        int rows = ps.executeUpdate();
                        statements.increment();
                        columnsWritten.add(columns.size());
                        if (rows == 0) {
                            main.logger().sendDebug("[DAO] Buffered write touched no row for "
                                    + entry.getKey() + " (the player may not exist yet).");
                        } else {
                            written.add(entry.getKey());
                        }
                    } catch (SQLException failure) {
                        if (firstFailure == null) firstFailure = failure;
                        requeue(entry.getKey(), slot, failure);
                        continue;
                    }
                    waiting.forEach(future -> future.complete(null));
                }
                if (firstFailure != null) {
                    main.logger().sendError("[DAO] Failed to write the buffered columns of some players : "
                            + firstFailure.getMessage());
                }
            } catch (SQLException e) {
                main.logger().sendError("[DAO] Failed to write buffered player columns : " + e.getMessage());
                // Not lost any more: back in the buffer for the next flush (see requeue).
                batch.forEach((uuid, slot) -> requeue(uuid, slot, e));
                return;
            }
            if (!written.isEmpty() && onFlushed != null) onFlushed.accept(written);
        };
        // One after the other: on a pool of several threads, a flush held up for a second could commit after the
        // next one, and an older value was then the one left in the database.
        synchronized (flushChain) {
            lastFlush = lastFlush.handle((done, failed) -> null).thenRunAsync(write, executor);
        }
    }

    /**
     * Puts back the values of a write that failed, for the next flush.
     *
     * <p>They used to be dropped: the futures failed, most callers ignore them, and a short database
     * outage lost a second of addon columns and time stamps. A value written again meanwhile is
     * newer and wins; the waiting futures stay waiting. Past {@value #MAX_ATTEMPTS} failed attempts
     * the values are given up, the futures fail, and the console lists what was lost.</p>
     */
    void requeue(String uuid, Pending failed, Exception cause) {
        Map<String, Object> columns;
        List<CompletableFuture<Void>> waiting;
        int attempts;
        synchronized (failed) {
            columns = new LinkedHashMap<>(failed.columns);
            waiting = new ArrayList<>(failed.waiting);
            attempts = failed.attempts + 1;
        }
        if (attempts >= MAX_ATTEMPTS) {
            main.logger().sendError("[DAO] Gave up writing " + columns.keySet() + " for " + uuid + " after "
                    + attempts + " attempts (" + cause.getMessage() + "): values lost " + columns);
            waiting.forEach(future -> future.completeExceptionally(cause));
            return;
        }
        pending.compute(uuid, (key, current) -> {
            Pending slot = current == null ? new Pending() : current;
            synchronized (slot) {
                columns.forEach(slot.columns::putIfAbsent);
                slot.waiting.addAll(waiting);
                slot.attempts = Math.max(slot.attempts, attempts);
            }
            return slot;
        });
    }

    /**
     * Says in the console what is still unwritten: at shutdown, after the last flush, when the
     * database refused it.
     */
    public void reportUnwritten() {
        pending.forEach((uuid, slot) -> {
            synchronized (slot) {
                if (slot.columns.isEmpty()) return;
                main.logger().sendError("[DAO] Not written at shutdown for " + uuid + ": " + slot.columns);
            }
        });
    }

    /**
     * Waits for the flushes already asked for: at shutdown, before the pools stop taking work. A flush chained behind
     * another is handed to the pool only when that one is done, and a pool already stopping would refuse it.
     *
     * @param seconds The longest wait.
     */
    public void awaitFlushes(long seconds) {
        CompletableFuture<Void> last;
        synchronized (flushChain) {
            last = lastFlush;
        }
        try {
            last.get(seconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Failed or too slow: said by the flush itself, and the shutdown goes on.
        }
    }

    /** Guards {@link #lastFlush}. */
    private final Object flushChain = new Object();

    /** The flush before the next one, which runs after it. */
    private CompletableFuture<Void> lastFlush = CompletableFuture.completedFuture(null);
}
