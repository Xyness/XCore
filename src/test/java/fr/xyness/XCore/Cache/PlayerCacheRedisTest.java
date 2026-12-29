package fr.xyness.XCore.Cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.xyness.XCore.Testing.Fakes;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

/**
 * The player cache over a real Redis (E1), run when {@code XCORE_TEST_REDIS} names one: Redis only
 * holds rows read from the database, a local write drops the Redis copy, and after another server's
 * notice the database is read rather than Redis.
 */
class PlayerCacheRedisTest {

    record Fake(UUID id, String name, int coins) {}

    private JedisPool pool;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final AtomicInteger dbReads = new AtomicInteger();
    private volatile Fake inDatabase;
    private final UUID id = UUID.randomUUID();
    private final String key = "xcore:players:uuid:" + id;

    @BeforeEach
    void setUp() {
        pool = Fakes.redis();
        assumeTrue(pool != null, "XCORE_TEST_REDIS is not set");
        inDatabase = new Fake(id, "Steve", 10);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        if (pool != null) {
            try (Jedis jedis = pool.getResource()) {
                jedis.del(key, "xcore:players:name:steve");
            }
            pool.close();
        }
    }

    private PlayerCache<Fake> cache() {
        return PlayerCache.<Fake>builder()
                .executor(executor)
                .jedisPool(pool)
                .redisTTL(60)
                .serializer(f -> f.id() + ";" + f.name() + ";" + f.coins())
                .deserializer(s -> {
                    String[] p = s.split(";");
                    return new Fake(UUID.fromString(p[0]), p[1], Integer.parseInt(p[2]));
                })
                .uuidExtractor(Fake::id)
                .nameExtractor(Fake::name)
                .findByUuidAsync(uuid -> {
                    dbReads.incrementAndGet();
                    Fake f = inDatabase;
                    return CompletableFuture.completedFuture(f.id().toString().equals(uuid) ? Optional.of(f) : Optional.empty());
                })
                .findByNameAsync(name -> CompletableFuture.completedFuture(Optional.empty()))
                .build();
    }

    private String inRedis() {
        try (Jedis jedis = pool.getResource()) {
            return jedis.get(key);
        }
    }

    private static void waitFor(Supplier<Boolean> condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 5_000;
        while (!condition.get() && System.currentTimeMillis() < end) Thread.sleep(20);
    }

    @Test
    void aRowReadFromTheDatabaseGoesToRedis() throws Exception {
        PlayerCache<Fake> here = cache();
        assertEquals(10, here.getPlayer(id).get(5, TimeUnit.SECONDS).orElseThrow().coins());
        waitFor(() -> inRedis() != null);
        assertEquals(id + ";Steve;10", inRedis());

        // Another server finds it in Redis, without reading the database.
        PlayerCache<Fake> there = cache();
        int reads = dbReads.get();
        assertEquals(10, there.getPlayer(id).get(5, TimeUnit.SECONDS).orElseThrow().coins());
        assertEquals(reads, dbReads.get());
    }

    @Test
    void aLocalWriteDropsTheRedisCopy() throws Exception {
        PlayerCache<Fake> here = cache();
        here.getPlayer(id).get(5, TimeUnit.SECONDS);
        waitFor(() -> inRedis() != null);

        Fake changed = new Fake(id, "Steve", 25);
        inDatabase = changed;
        here.updateAfterWrite(changed);
        assertEquals(25, here.getPlayerSync(id).orElseThrow().coins(), "L1 has the new value at once");
        waitFor(() -> inRedis() == null);
        assertNull(inRedis(), "Redis never holds a value the database does not");
    }

    @Test
    void afterAnotherServersNoticeTheDatabaseIsRead() throws Exception {
        PlayerCache<Fake> here = cache();
        here.getPlayer(id).get(5, TimeUnit.SECONDS);
        waitFor(() -> inRedis() != null);

        // Another server wrote the row, but its notice beat its Redis delete: Redis is stale.
        inDatabase = new Fake(id, "Steve", 99);
        here.invalidateByUuid(id);
        int reads = dbReads.get();
        assertEquals(99, here.getPlayer(id).get(5, TimeUnit.SECONDS).orElseThrow().coins());
        assertEquals(reads + 1, dbReads.get());
    }

    @Test
    void evictionsRemoveTheKeys() throws Exception {
        PlayerCache<Fake> here = cache();
        here.getPlayer(id).get(5, TimeUnit.SECONDS);
        waitFor(() -> inRedis() != null);
        here.evictFromRedisNow(java.util.List.of(id));
        assertNull(inRedis());
    }
}
