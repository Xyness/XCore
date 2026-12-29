package fr.xyness.XCore.Sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fr.xyness.XCore.API.DatabaseType;
import fr.xyness.XCore.Testing.Fakes;
import redis.clients.jedis.JedisPool;

/**
 * Two servers talking through a real transport: Redis when {@code XCORE_TEST_REDIS} names one, the
 * xcore_sync table when {@code XCORE_TEST_MYSQL} does. Messages about one key arrive in the order
 * they were sent (M8), and with a secret set, only signed ones arrive (M7).
 */
class SyncTransportIntegrationTest {

    private final List<SyncManager> started = new ArrayList<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(8);
    private JedisPool pool;

    @AfterEach
    void tearDown() {
        started.forEach(SyncManager::stop);
        executor.shutdownNow();
        if (pool != null) pool.close();
    }

    private SyncManager server(String name, JedisPool redis, DataSource database) {
        SyncManager sync = new SyncManager(redis, database, DatabaseType.MYSQL, executor, executor,
                2, 60, name, msg -> {}, msg -> {}, msg -> {});
        started.add(sync);
        return sync;
    }

    private static void waitFor(BooleanSupplier condition, long millis) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(25);
    }

    /** Sends 300 messages on one key, and a few from a server without the secret. */
    private void orderAndSignature(JedisPool redis, DataSource database) throws Exception {
        String channel = "it" + System.nanoTime();
        SyncManager sender = server("alpha", redis, database);
        SyncManager receiver = server("beta", redis, database);
        SyncManager stranger = server("gamma", redis, database);
        sender.setSecret("a shared secret");
        receiver.setSecret("a shared secret");

        List<String> got = new CopyOnWriteArrayList<>();
        receiver.registerChannel(channel, message -> {
            // A slow handler: without ordering, later messages would overtake it.
            if (message.payload().endsWith("0")) {
                try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            got.add(message.payload());
        });
        sender.registerChannel(channel, message -> {});
        stranger.registerChannel(channel, message -> {});
        for (SyncManager sync : started) sync.start();
        Thread.sleep(500);   // subscriptions in place

        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            sent.add(String.valueOf(i));
            sender.publish(channel, new SyncMessage("SET", "same-key", String.valueOf(i)));
        }
        for (int i = 0; i < 5; i++) stranger.publish(channel, new SyncMessage("SET", "same-key", "forged" + i));

        waitFor(() -> got.size() >= 300 && receiver.rejectedMessages() >= 5, 20_000);
        assertEquals(sent, got, "every signed message, in order, and nothing forged");
        assertTrue(receiver.rejectedMessages() >= 5, "the unsigned messages were counted");
    }

    @Test
    void redisKeepsTheOrderAndDropsUnsignedMessages() throws Exception {
        pool = Fakes.redis();
        assumeTrue(pool != null, "XCORE_TEST_REDIS is not set");
        orderAndSignature(pool, null);
    }

    @Test
    void theDatabaseTransportKeepsTheOrderAndDropsUnsignedMessages() throws Exception {
        DataSource database = Fakes.mysql();
        assumeTrue(database != null, "XCORE_TEST_MYSQL is not set");
        orderAndSignature(null, database);
    }
}
