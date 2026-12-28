package fr.xyness.XCore.Cache;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import fr.xyness.XCore.Models.PlayerTempData;

import com.github.benmanes.caffeine.cache.AsyncCacheLoader;
import com.github.benmanes.caffeine.cache.AsyncLoadingCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

/**
 * Multi-level player data cache with Mojang API integration and circuit breaker.
 * <p>
 * This is the XCore V2 port of PlayersAPI's PlayerCache. It manages two async
 * Caffeine caches (UUID-based and name-based) backed by Redis (L2) and a
 * database loader (L3). Mojang UUID and skin texture lookups use a dedicated
 * circuit breaker and rate limiter.
 * </p>
 * <p>
 * Unlike the generic {@link CacheRegion}, this class is specialized for the
 * {@code players} table and includes Mojang API integration, head texture
 * resolution, and cross-cache consistency between UUID and name lookups.
 * </p>
 *
 * @param <P> The player data type (must be serializable to/from JSON).
 */
public class PlayerCache<P> {

    private static final String NONE = "none";
    private static final String REDIS_PREFIX_UUID = "xcore:players:uuid:";
    private static final String REDIS_PREFIX_NAME = "xcore:players:name:";
    private static final String REDIS_PREFIX_MOJANG = "xcore:players:mojang:";
    private static final String REDIS_PREFIX_SKIN = "xcore:players:skin:";
    private static final String MOJANG_API_URL = "https://api.mojang.com/users/profiles/minecraft/";
    private static final String MOJANG_PROFILE_API_URL = "https://sessionserver.mojang.com/session/minecraft/profile/";
    /**
     * Retries on an HTTP 429 from Mojang.
     *
     * <p>Caffeine's synchronous loader means the backoff is a real {@link Thread#sleep} on a pool
     * thread, so the total is kept short on purpose: 250ms + 500ms, never the several seconds a
     * 1s-doubling schedule would cost. The API concurrency permit is released before sleeping, so
     * other lookups keep flowing meanwhile.</p>
     */
    private static final int MAX_RETRIES = 2;
    private static final long RATE_LIMIT_BASE_DELAY_MS = 250;

    /** Requests to Mojang running at once for the asynchronous lookups, at most. */
    private static final int MOJANG_THREADS = 4;

    /** Asynchronous lookups waiting for one of those threads, at most; past it they fail at once. */
    private static final int MOJANG_QUEUE = 512;

    private final Executor executor;

    /**
     * Where the asynchronous Mojang lookups run: a few threads of their own.
     *
     * <p>A request to Mojang can wait for a permit, then for its connect and read timeouts, then
     * again for each retry after a 429. Run on the work pool, a burst of new players held its threads
     * for as long, and what the pool is for — cache callbacks, the UUID-change handlers and their
     * timers — waited behind them. Run on a login's own thread, it kept that login past the time it
     * was meant to wait. Here it holds nothing but these threads, and a lookup that finds them all
     * busy and the queue full fails at once instead of piling up.</p>
     */
    private final java.util.concurrent.ThreadPoolExecutor mojangExecutor;
    private final JedisPool jedisPool;
    private final int redisTTL;
    private final AsyncLoadingCache<UUID, Optional<P>> uuidToPlayers;
    private final AsyncLoadingCache<String, Optional<P>> nameToPlayers;

    private final int apiTimeoutMs;
    private final String userAgent;
    private final Semaphore apiSemaphore;
    private final MojangCircuitBreaker circuitBreaker;

    private final LoadingCache<String, String> mojangUUIDCache;
    private final LoadingCache<String, String> skinCache;
    private final LoadingCache<UUID, PlayerTempData> playersTempCache;

    /**
     * Players another server has just written, with the time (nanoTime) until which their next load
     * by UUID skips Redis and reads the database.
     *
     * <p>The writer drops the Redis copy before it tells the others, but a server that read the row
     * from the database a moment earlier can still be writing that older copy back to Redis. For a
     * few seconds after a notice, the database is the only answer trusted.</p>
     */
    private final ConcurrentHashMap<UUID, Long> skipRedisUntil = new ConcurrentHashMap<>();

    /** How long a notice from another server keeps loads of that player off Redis. */
    private static final long SKIP_REDIS_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Temporary data of the players who are connected: held here, it does not expire. */
    private final java.util.concurrent.ConcurrentHashMap<UUID, PlayerTempData> connectedTempData =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final LongAdder mojangCacheHits = new LongAdder();
    private final LongAdder mojangCacheMisses = new LongAdder();
    private final LongAdder skinCacheHits = new LongAdder();
    private final LongAdder skinCacheMisses = new LongAdder();
    private final LongAdder apiCalls = new LongAdder();
    private final LongAdder apiFailures = new LongAdder();
    private final LongAdder dbReads = new LongAdder();
    private final LongAdder dbWrites = new LongAdder();
    private final LongAdder apiRateLimits = new LongAdder();

    // Addon-provided callbacks
    private final Function<P, String> serializer;
    private final Function<String, P> deserializer;
    private final Function<P, UUID> uuidExtractor;
    private final Function<P, String> nameExtractor;
    private final Function<String, CompletableFuture<Optional<P>>> findByUuidAsync;
    private final Function<String, CompletableFuture<Optional<P>>> findByNameAsync;
    private final Function<List<String>, CompletableFuture<Map<String, Optional<P>>>> findByUuidsAsync;
    private final LogCallback logDebug;
    private final LogCallback logWarning;
    private final LogCallback logError;

    /**
     * Functional interface for log callbacks.
     */
    @FunctionalInterface
    public interface LogCallback {
        void log(String message);
    }

    /**
     * Creates a new PlayerCache.
     *
     * @param builder The builder with all configuration and callbacks.
     */
    private PlayerCache(Builder<P> builder) {
        this.executor = builder.executor;
        this.jedisPool = builder.jedisPool;
        this.redisTTL = builder.redisTTL;
        this.apiTimeoutMs = builder.apiTimeoutMs;
        this.userAgent = builder.userAgent;
        this.apiSemaphore = new Semaphore(builder.maxApiConcurrency);
        this.circuitBreaker = new MojangCircuitBreaker(builder.cbThreshold, builder.cbOpenMinutes);
        this.serializer = builder.serializer;
        this.deserializer = builder.deserializer;
        this.uuidExtractor = builder.uuidExtractor;
        this.nameExtractor = builder.nameExtractor;
        this.findByUuidAsync = builder.findByUuidAsync;
        this.findByNameAsync = builder.findByNameAsync;
        this.findByUuidsAsync = builder.findByUuidsAsync;
        this.logDebug = builder.logDebug != null ? builder.logDebug : msg -> {};
        this.logWarning = builder.logWarning != null ? builder.logWarning : msg -> {};
        this.logError = builder.logError != null ? builder.logError : msg -> {};

        int mojangThreads = Math.max(1, Math.min(MOJANG_THREADS, builder.maxApiConcurrency));
        this.mojangExecutor = new java.util.concurrent.ThreadPoolExecutor(
                mojangThreads, mojangThreads, 30L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(MOJANG_QUEUE),
                r -> { Thread t = new Thread(r, "XCore-Mojang"); t.setDaemon(true); return t; },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        this.mojangExecutor.allowCoreThreadTimeOut(true);

        // A lookup that could not be made — Mojang down or slow, the circuit open, no permit in time
        // — throws (MojangUnavailable) instead of answering "none": nothing is cached for it, here or
        // in Redis, and the next lookup asks again. "none" stays what Mojang itself answers for a name
        // no account has. Taken for each other, a failure was remembered for an hour, network-wide,
        // as "this name has no Mojang account".
        this.mojangUUIDCache = Caffeine.newBuilder()
                .expireAfterWrite(1, TimeUnit.HOURS).maximumSize(builder.mojangCacheSize)
                .build(playerName -> {
                    String fromRedis = getStringFromRedis(REDIS_PREFIX_MOJANG + playerName.toLowerCase());
                    if (fromRedis != null) return fromRedis;
                    String uuid = getUUIDFromMojang(playerName);
                    String result = uuid == null ? NONE : uuid;
                    putStringToRedis(REDIS_PREFIX_MOJANG + playerName.toLowerCase(), result);
                    return result;
                });

        this.skinCache = Caffeine.newBuilder()
                .expireAfterWrite(1, TimeUnit.HOURS).maximumSize(builder.mojangCacheSize)
                .build(mojangUUID -> {
                    if (mojangUUID == null || mojangUUID.equals(NONE)) return NONE;
                    String fromRedis = getStringFromRedis(REDIS_PREFIX_SKIN + mojangUUID);
                    if (fromRedis != null) return fromRedis;
                    String skin = getSkinURL(mojangUUID);
                    String result = skin == null ? NONE : skin;
                    putStringToRedis(REDIS_PREFIX_SKIN + mojangUUID, result);
                    return result;
                });

        this.uuidToPlayers = Caffeine.newBuilder()
                .maximumSize(builder.maxCacheSize).executor(executor).recordStats()
                .expireAfterAccess(builder.cacheTTLMinutes, TimeUnit.MINUTES)
                // Deliberately no Redis cleanup on eviction. L2 is shared by every server: dropping
                // an entry here because *this* server stopped using it would invalidate the copy the
                // others still rely on. Redis expires on its own TTL, and a genuine deletion goes
                // through removeFromCache().
                .removalListener((UUID key, Optional<P> value, com.github.benmanes.caffeine.cache.RemovalCause cause) -> {
                    if (cause.wasEvicted() && value != null && value.isPresent()) {
                        logDebug.log("L1 evicted " + nameExtractor.apply(value.get()) + " (Redis entry left intact).");
                    }
                })
                .buildAsync(new AsyncCacheLoader<UUID, Optional<P>>() {
                    @Override
                    public CompletableFuture<? extends Optional<P>> asyncLoad(UUID key, Executor exec) {
                        if (redisSkipped(key)) return readThrough(() -> findByUuidAsync.apply(key.toString()));
                        return loadOne(() -> getPlayerFromRedis(REDIS_PREFIX_UUID + key),
                                () -> findByUuidAsync.apply(key.toString()), exec);
                    }

                    @Override
                    public CompletableFuture<? extends Map<? extends UUID, ? extends Optional<P>>> asyncLoadAll(
                            Set<? extends UUID> keys, Executor exec) {
                        // One MGET rather than one GET per key: prefetching the online players used
                        // to cost one Redis round trip per player, run back to back. It leaves the
                        // calling thread like the single lookups do: getAll() runs this loader there.
                        List<UUID> keyList = new ArrayList<>(keys);
                        if (jedisPool == null) return loadMissing(keyList, null);
                        return CompletableFuture.supplyAsync(() -> mgetPlayers(keyList), exec)
                                .thenCompose(payloads -> loadMissing(keyList, payloads));
                    }
                });

        this.nameToPlayers = Caffeine.newBuilder()
                .maximumSize(builder.maxCacheSize).executor(executor).recordStats()
                .expireAfterAccess(builder.cacheTTLMinutes, TimeUnit.MINUTES)
                .buildAsync(new AsyncCacheLoader<String, Optional<P>>() {
                    @Override
                    public CompletableFuture<? extends Optional<P>> asyncLoad(String key, Executor exec) {
                        return loadOne(() -> getPlayerByNameFromRedis(key), () -> findByNameAsync.apply(key), exec);
                    }
                });

        this.playersTempCache = Caffeine.newBuilder()
                .expireAfterAccess(5, TimeUnit.MINUTES)
                .maximumSize(10_000)
                // Comme les deux caches ci-dessus : l'entretien (expiration, éviction) part sur
                // le pool du plugin au lieu du thread appelant, qui est ici un thread de jeu.
                .executor(executor)
                .build(uuid -> new PlayerTempData(uuid));
    }

    // -- Redis helpers --

    private String getStringFromRedis(String key) {
        if (jedisPool == null) return null;
        try (Jedis jedis = jedisPool.getResource()) { return jedis.get(key); }
        catch (Exception e) { logError.log("Redis read error : " + e.getMessage()); return null; }
    }

    private void putStringToRedis(String key, String value) {
        if (jedisPool == null) return;
        try (Jedis jedis = jedisPool.getResource()) { jedis.setex(key, redisTTL, value); }
        catch (Exception e) { logError.log("Redis write error : " + e.getMessage()); }
    }

    private Optional<P> getPlayerFromRedis(String key) {
        if (jedisPool == null) return null;
        try (Jedis jedis = jedisPool.getResource()) {
            String json = jedis.get(key);
            if (json == null) return null;
            return Optional.ofNullable(deserializer.apply(json));
        } catch (Exception e) { logError.log("Redis read error : " + e.getMessage()); return null; }
    }

    /**
     * Writes a player to L2, off the calling thread and pipelined.
     *
     * <p>The name key holds the UUID, not a second copy of the player: two copies double the write
     * and can disagree with each other.</p>
     */
    private void putToRedis(P data) {
        if (jedisPool == null) return;
        String uuid = uuidExtractor.apply(data).toString();
        String uuidKey = REDIS_PREFIX_UUID + uuid;
        String nameKey = REDIS_PREFIX_NAME + nameExtractor.apply(data).toLowerCase();
        executor.execute(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                String json = serializer.apply(data);
                var pipeline = jedis.pipelined();
                pipeline.setex(uuidKey, redisTTL, json);
                pipeline.setex(nameKey, redisTTL, uuid);
                pipeline.sync();
            } catch (Exception e) { logError.log("Redis write error : " + e.getMessage()); }
        });
    }

    /**
     * Reads a player from L2 by name, following the pointer the name key holds.
     *
     * @param name The player name, any case.
     * @return The player, or {@code null} when L2 does not have them.
     */
    private Optional<P> getPlayerByNameFromRedis(String name) {
        if (jedisPool == null) return null;
        try (Jedis jedis = jedisPool.getResource()) {
            String pointer = jedis.get(REDIS_PREFIX_NAME + name.toLowerCase());
            if (pointer == null) return null;
            // Entries written before the name key became a pointer still hold the whole player.
            if (pointer.startsWith("{")) return Optional.ofNullable(deserializer.apply(pointer));
            String json = jedis.get(REDIS_PREFIX_UUID + pointer);
            if (json == null) return null;
            return Optional.ofNullable(deserializer.apply(json));
        } catch (Exception e) {
            logError.log("Redis read error : " + e.getMessage());
            return null;
        }
    }

    /**
     * Reads several players from L2 in a single round trip.
     *
     * @param keys The player UUIDs, in order.
     * @return The JSON payloads in the same order ({@code null} for a miss), or {@code null} when
     *         Redis is unavailable.
     */
    private List<String> mgetPlayers(List<UUID> keys) {
        if (jedisPool == null || keys.isEmpty()) return null;
        String[] redisKeys = new String[keys.size()];
        for (int i = 0; i < keys.size(); i++) redisKeys[i] = REDIS_PREFIX_UUID + keys.get(i);
        try (Jedis jedis = jedisPool.getResource()) {
            return jedis.mget(redisKeys);
        } catch (Exception e) {
            logError.log("Redis batch read error : " + e.getMessage());
            return null;
        }
    }

    private void removeFromRedis(P data) {
        if (jedisPool == null) return;
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.del(REDIS_PREFIX_UUID + uuidExtractor.apply(data),
                      REDIS_PREFIX_NAME + nameExtractor.apply(data).toLowerCase());
        } catch (Exception e) { logError.log("Redis delete error : " + e.getMessage()); }
    }

    /**
     * Drops a player's row from L2, off the calling thread.
     *
     * <p>For a write made straight to the database by a server that does not hold the row (a balance changed for a
     * player who is elsewhere): the copy in L2 is then older than the database, and it is what the next server to
     * load the player would read.</p>
     *
     * @param uuid The player.
     */
    public void evictFromRedis(UUID uuid) {
        if (jedisPool == null || uuid == null) return;
        executor.execute(() -> {
            try (Jedis jedis = jedisPool.getResource()) {
                jedis.del(REDIS_PREFIX_UUID + uuid);
            } catch (Exception e) { logError.log("Redis delete error : " + e.getMessage()); }
        });
    }

    /**
     * Drops several players' rows from L2 in one round trip, on the calling thread.
     *
     * <p>Called right before the notice that tells the other servers these rows changed, so that
     * the notice never reaches a server before the old copy is gone from Redis.</p>
     *
     * @param uuids The players, by server UUID.
     */
    public void evictFromRedisNow(java.util.Collection<UUID> uuids) {
        if (jedisPool == null || uuids == null || uuids.isEmpty()) return;
        String[] keys = new String[uuids.size()];
        int i = 0;
        for (UUID uuid : uuids) keys[i++] = REDIS_PREFIX_UUID + uuid;
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.del(keys);
        } catch (Exception e) { logError.log("Redis delete error : " + e.getMessage()); }
    }

    /**
     * Another server says this player's row changed: the next load by UUID reads the database,
     * not Redis, for a few seconds.
     *
     * @param uuid The player.
     */
    public void skipRedisFor(UUID uuid) {
        if (jedisPool == null || uuid == null) return;
        long until = System.nanoTime() + SKIP_REDIS_NANOS;
        skipRedisUntil.put(uuid, until);
        if (skipRedisUntil.size() > 10_000) {
            long now = System.nanoTime();
            skipRedisUntil.values().removeIf(t -> t - now < 0);
        }
    }

    /** Whether a load of this player must skip Redis (see {@link #skipRedisFor(UUID)}). */
    private boolean redisSkipped(UUID uuid) {
        Long until = skipRedisUntil.get(uuid);
        if (until == null) return false;
        if (until - System.nanoTime() < 0) {
            skipRedisUntil.remove(uuid, until);
            return false;
        }
        return true;
    }

    private void removeNameFromRedis(String name) {
        if (jedisPool == null) return;
        try (Jedis jedis = jedisPool.getResource()) { jedis.del(REDIS_PREFIX_NAME + name.toLowerCase()); }
        catch (Exception e) { logError.log("Redis delete error : " + e.getMessage()); }
    }

    // -- Loading (L2, then L3) --

    /**
     * Looks a player up in Redis, then in the database, without making the caller wait.
     *
     * <p>Caffeine calls a loader on the thread that asked for the key — a command, a menu, a
     * placeholder: the server thread, more often than not — and from inside its own bookkeeping for
     * that key. The Redis reads used to happen right there, before the future was even handed back:
     * two round trips for a lookup by name, the tick waiting on both, and on Redis itself whenever its
     * pool had no free connection. They now go to the pool, as the database read after them always
     * has. An L1 hit never reaches the loader and is still answered on the spot.</p>
     *
     * @param fromRedis Reads L2: the player, or {@code null} when Redis does not have them.
     * @param fromDb    Starts the database read.
     * @param exec      The cache's executor.
     * @return A future completing with the player, or empty when the database has no such player.
     */
    private CompletableFuture<Optional<P>> loadOne(Supplier<Optional<P>> fromRedis,
                                                  Supplier<CompletableFuture<Optional<P>>> fromDb,
                                                  Executor exec) {
        if (jedisPool == null) return readThrough(fromDb);
        return CompletableFuture.supplyAsync(fromRedis, exec)
                .thenCompose(found -> found != null ? CompletableFuture.completedFuture(found) : readThrough(fromDb));
    }

    /** The database step of a lookup: counted, and written back to L2 when the player exists. */
    private CompletableFuture<Optional<P>> readThrough(Supplier<CompletableFuture<Optional<P>>> fromDb) {
        dbReads.increment();
        return fromDb.get().thenApply(opt -> {
            opt.ifPresent(this::putToRedis);
            return opt;
        });
    }

    /**
     * Finishes a batch lookup: decodes what Redis returned and reads everyone else from the database.
     *
     * @param keys     The players asked for.
     * @param payloads The MGET answer, in the order of {@code keys}; {@code null} without Redis or when
     *                 it failed.
     * @return A future completing with an entry for every key, empty for a player found nowhere.
     */
    private CompletableFuture<Map<UUID, Optional<P>>> loadMissing(List<UUID> keys, List<String> payloads) {
        // Concurrent: without the batch query, one lookup per player fills it from as many threads.
        Map<UUID, Optional<P>> result = new ConcurrentHashMap<>();
        List<String> dbMisses = new ArrayList<>();

        for (int i = 0; i < keys.size(); i++) {
            UUID key = keys.get(i);
            String json = (payloads == null || i >= payloads.size()) ? null : payloads.get(i);
            P value = null;
            if (json != null) {
                try { value = deserializer.apply(json); }
                catch (Exception e) { logDebug.log("Bad L2 payload for " + key + " : " + e.getMessage()); }
            }
            if (value != null) {
                result.put(key, Optional.of(value));
            } else {
                dbMisses.add(key.toString());
            }
        }

        if (dbMisses.isEmpty()) {
            return CompletableFuture.completedFuture(result);
        }

        if (findByUuidsAsync == null) {
            // Fallback to individual lookups
            CompletableFuture<?>[] futures = new CompletableFuture[dbMisses.size()];
            for (int i = 0; i < dbMisses.size(); i++) {
                String uuidStr = dbMisses.get(i);
                UUID uuid = UUID.fromString(uuidStr);
                dbReads.increment();
                futures[i] = findByUuidAsync.apply(uuidStr).thenAccept(opt -> {
                    opt.ifPresent(this::putToRedis);
                    result.put(uuid, opt);
                });
            }
            return CompletableFuture.allOf(futures).thenApply(v -> result);
        }

        dbReads.add(dbMisses.size());
        return findByUuidsAsync.apply(dbMisses).thenApply(dbResult -> {
            for (String uuidStr : dbMisses) {
                UUID uuid = UUID.fromString(uuidStr);
                Optional<P> fromDb = dbResult.getOrDefault(uuidStr, Optional.empty());
                fromDb.ifPresent(this::putToRedis);
                result.put(uuid, fromDb);
            }
            return result;
        });
    }

    // -- Cache operations --

    /**
     * Clears all L1 caches (UUID, name, Mojang UUID, skin).
     */
    public void clearAll() {
        uuidToPlayers.synchronous().invalidateAll();
        nameToPlayers.synchronous().invalidateAll();
        mojangUUIDCache.invalidateAll();
        skinCache.invalidateAll();
        logDebug.log("All caches cleared.");
    }

    /**
     * Deletes every cached player entry from Redis (L2).
     * <p>
     * Needed after a bulk database write that bypasses the per-player write path
     * (which normally refreshes Redis itself): without this, L2 would keep serving
     * the pre-update values until its TTL expires.
     */
    public void clearRedis() {
        if (jedisPool == null) return;
        try (Jedis jedis = jedisPool.getResource()) {
            for (String prefix : new String[]{REDIS_PREFIX_UUID, REDIS_PREFIX_NAME}) {
                ScanParams params = new ScanParams().match(prefix + "*").count(500);
                String cursor = ScanParams.SCAN_POINTER_START;
                do {
                    ScanResult<String> scan = jedis.scan(cursor, params);
                    List<String> keys = scan.getResult();
                    if (!keys.isEmpty()) jedis.del(keys.toArray(new String[0]));
                    cursor = scan.getCursor();
                } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
            }
            logDebug.log("Redis player cache cleared.");
        } catch (Exception e) {
            logError.log("Redis clear error : " + e.getMessage());
        }
    }

    /**
     * Force-reloads a player by UUID, refreshing L1 from L2/L3.
     *
     * @param uuid The player's server UUID.
     */
    public void forceReloadByUUID(UUID uuid) {
        uuidToPlayers.synchronous().refresh(uuid);
        uuidToPlayers.get(uuid).thenAccept(opt ->
            opt.ifPresent(data -> nameToPlayers.synchronous().put(nameExtractor.apply(data).toLowerCase(), opt)));
    }

    /**
     * Force-reloads a player by name, refreshing L1 from L2/L3.
     *
     * @param name The player's name.
     */
    public void forceReloadByName(String name) {
        String nameKey = name.toLowerCase();
        nameToPlayers.synchronous().refresh(nameKey);
        nameToPlayers.get(nameKey).thenAccept(opt ->
            opt.ifPresent(data -> uuidToPlayers.synchronous().put(uuidExtractor.apply(data), opt)));
    }

    /**
     * Adds or updates a player in L1 and L2.
     *
     * @param playerData The player data to cache.
     * @return {@code true} if the data was successfully stored in both UUID and name caches.
     */
    public boolean addOrUpdateToCache(P playerData) {
        Optional<P> opt = Optional.of(playerData);
        UUID uuid = uuidExtractor.apply(playerData);
        String name = nameExtractor.apply(playerData);
        String nameKey = name.toLowerCase();

        uuidToPlayers.synchronous().asMap().put(uuid, opt);
        nameToPlayers.synchronous().put(nameKey, opt);
        putToRedis(playerData);

        logDebug.log("Cache updated for " + name + ".");
        return uuidToPlayers.getIfPresent(uuid) != null && nameToPlayers.getIfPresent(nameKey) != null;
    }

    /**
     * A column of this player's row was just changed on this server: L1 takes the new value at once,
     * and L2 drops its copy.
     *
     * <p>L2 used to receive the whole row instead. Two servers changing two different columns of the
     * same player then overwrote each other's change in Redis (the last one to write won the whole
     * row), and every other server reloaded the loser's view from there for up to an hour. Now
     * nothing but a row read from the database goes into Redis; the write itself reaches the
     * database through the write buffer, which drops the Redis copy again right before the other
     * servers are told (see {@link #evictFromRedisNow(java.util.Collection)}).</p>
     *
     * @param playerData The player data, already holding the new value.
     */
    public void updateAfterWrite(P playerData) {
        Optional<P> opt = Optional.of(playerData);
        UUID uuid = uuidExtractor.apply(playerData);
        uuidToPlayers.synchronous().asMap().put(uuid, opt);
        nameToPlayers.synchronous().put(nameExtractor.apply(playerData).toLowerCase(), opt);
        evictFromRedis(uuid);
    }

    /**
     * Removes a player from L1 and L2.
     *
     * @param playerData The player data to remove.
     * @return {@code true} if the data was successfully removed from both caches.
     */
    public boolean removeFromCache(P playerData) {
        UUID uuid = uuidExtractor.apply(playerData);
        String name = nameExtractor.apply(playerData);
        String nameKey = name.toLowerCase();
        uuidToPlayers.synchronous().invalidate(uuid);
        nameToPlayers.synchronous().invalidate(nameKey);
        removeFromRedis(playerData);

        logDebug.log("Cache cleared for " + name + ".");
        return uuidToPlayers.getIfPresent(uuid) == null && nameToPlayers.getIfPresent(nameKey) == null;
    }

    /**
     * Updates L1 only, without touching Redis or triggering sync.
     * Used by sync implementations for cross-server propagation.
     *
     * @param playerData The player data to put into L1.
     */
    public void updateLocal(P playerData) {
        UUID uuid = uuidExtractor.apply(playerData);
        String name = nameExtractor.apply(playerData);
        if (uuidToPlayers.synchronous().getIfPresent(uuid) != null) {
            Optional<P> opt = Optional.of(playerData);
            uuidToPlayers.synchronous().put(uuid, opt);
            nameToPlayers.synchronous().put(name.toLowerCase(), opt);
        }
    }

    /**
     * Invalidates L1 for a player without touching Redis.
     * Used by sync implementations for cross-server removal.
     *
     * @param uuid The player's server UUID.
     * @param name The player's name.
     */
    public void invalidateLocal(UUID uuid, String name) {
        uuidToPlayers.synchronous().invalidate(uuid);
        nameToPlayers.synchronous().invalidate(name.toLowerCase());
    }

    /**
     * Drops the local copy of a player, by UUID alone.
     *
     * <p>Called when another server says the row changed. That server dropped the Redis copy before
     * it said so, and for a few seconds the next load of this player reads the database directly
     * (see {@link #skipRedisFor(UUID)}).</p>
     *
     * @param uuid The player's server UUID.
     */
    public void invalidateByUuid(UUID uuid) {
        skipRedisFor(uuid);
        Optional<P> current = uuidToPlayers.synchronous().getIfPresent(uuid);
        uuidToPlayers.synchronous().invalidate(uuid);
        if (current != null && current.isPresent()) {
            nameToPlayers.synchronous().invalidate(nameExtractor.apply(current.get()).toLowerCase());
        }
    }

    /**
     * Serializes player data to JSON using the addon-provided serializer.
     *
     * @param data The player data.
     * @return The JSON string.
     */
    public String serializePlayerData(P data) {
        return serializer.apply(data);
    }

    /**
     * Deserializes player data from JSON using the addon-provided deserializer.
     *
     * @param json The JSON string.
     * @return The player data, or {@code null} if deserialization fails.
     */
    public P deserializePlayerData(String json) {
        try {
            return deserializer.apply(json);
        } catch (Exception e) {
            logDebug.log("Failed to deserialize PlayerData : " + e.getMessage());
            return null;
        }
    }

    // -- Mojang API --

    /**
     * Fetches the Mojang UUID from the local Mojang UUID cache (which itself
     * checks Redis L2 and the Mojang API as needed), on the calling thread.
     *
     * <p>Mojang ignores case: this is the account that owns the name in whatever spelling, not
     * necessarily one that ever used this spelling. It says who owns a name, never that a
     * connection is that owner.</p>
     *
     * @param playerName The player name.
     * @return The Mojang UUID string, or {@code "none"} if unavailable.
     */
    public String fetchMojangUUID(String playerName) {
        // Lower-cased so "Xyness" and "xyness" share one entry, as they already do in Redis.
        String val;
        try {
            val = mojangUUIDCache.get(playerName.toLowerCase());
        } catch (MojangUnavailable unavailable) {
            mojangCacheMisses.increment();
            return NONE;
        }
        if (val.equals(NONE)) { mojangCacheMisses.increment(); return NONE; }
        mojangCacheHits.increment();
        return val;
    }

    /**
     * Fetches the Mojang UUID owning a name without making the caller wait: answered at once when it
     * is cached, otherwise on the Mojang threads (see {@link #mojangExecutor}).
     *
     * <p>Unlike {@link #fetchMojangUUID(String)}, a lookup that could not be made is not answered
     * {@code "none"}: the future fails, so a caller can tell "this name has no Mojang account" from
     * "Mojang could not be asked".</p>
     *
     * @param playerName The player name.
     * @return A future completing with the Mojang UUID, or {@code "none"} when Mojang knows no
     *         account under that name; failing when Mojang could not be asked.
     */
    public CompletableFuture<String> fetchMojangUUIDAsync(String playerName) {
        String key = playerName.toLowerCase();
        String cached = mojangUUIDCache.getIfPresent(key);
        if (cached != null) {
            if (cached.equals(NONE)) mojangCacheMisses.increment(); else mojangCacheHits.increment();
            return CompletableFuture.completedFuture(cached);
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                String val = mojangUUIDCache.get(key);
                if (val.equals(NONE)) mojangCacheMisses.increment(); else mojangCacheHits.increment();
                return val;
            }, mojangExecutor);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            return CompletableFuture.failedFuture(new MojangUnavailable("too many Mojang lookups waiting"));
        }
    }

    /**
     * Fetches a skin texture without making the caller wait: answered at once when it is cached,
     * otherwise on the Mojang threads. Never fails.
     *
     * @param mojangUUID      The Mojang UUID.
     * @param currentFallback What to answer when there is no skin to be had.
     * @return A future completing with the skin URL, or the fallback.
     */
    public CompletableFuture<String> fetchSkinTextureAsync(String mojangUUID, String currentFallback) {
        if (mojangUUID == null || mojangUUID.isBlank() || NONE.equalsIgnoreCase(mojangUUID)) {
            return CompletableFuture.completedFuture(currentFallback);
        }
        String cached = skinCache.getIfPresent(mojangUUID);
        if (cached != null) {
            if (cached.equals(NONE)) { skinCacheMisses.increment(); return CompletableFuture.completedFuture(currentFallback); }
            skinCacheHits.increment();
            return CompletableFuture.completedFuture(cached);
        }
        try {
            return CompletableFuture.supplyAsync(() -> fetchSkinTexture(mojangUUID, currentFallback), mojangExecutor)
                    .exceptionally(error -> currentFallback);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            return CompletableFuture.completedFuture(currentFallback);
        }
    }

    /**
     * Mojang could not be asked about a name: down, slow, refusing, the circuit breaker open, or no
     * request permit in time. Thrown by the lookup so that Caffeine caches nothing for it.
     */
    public static final class MojangUnavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MojangUnavailable(String reason) {
            super(reason, null, false, false);
        }
    }

    /**
     * Fetches the skin texture URL from the local skin cache.
     *
     * @param mojangUUID      The Mojang UUID.
     * @param currentFallback The fallback texture if the lookup fails.
     * @return The skin URL, or the fallback.
     */
    public String fetchSkinTexture(String mojangUUID, String currentFallback) {
        String val = skinCache.get(mojangUUID);
        if (val == null || val.equals(NONE)) { skinCacheMisses.increment(); return currentFallback; }
        skinCacheHits.increment();
        return val;
    }

    /** What a Mojang account name can be made of: anything else has no account, and is not asked about. */
    private static final java.util.regex.Pattern MOJANG_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,16}");

    /**
     * Asks Mojang for the account owning a name.
     *
     * @return The dashed Mojang UUID, or {@code null} when no account has that name.
     * @throws MojangUnavailable When Mojang could not be asked: nothing is to be cached then.
     */
    private String getUUIDFromMojang(String playerName) {
        // A Bedrock name with its Floodgate prefix, for one: Mojang answers 400 for it.
        if (!MOJANG_NAME.matcher(playerName).matches()) return null;
        if (!circuitBreaker.allowRequest()) {
            logDebug.log("Circuit breaker OPEN, skipping Mojang UUID lookup for " + playerName + ".");
            throw new MojangUnavailable("the Mojang API is not being asked for a while (circuit breaker open)");
        }
        apiCalls.increment();
        return callMojangUUIDWithRetry(playerName, 0);
    }

    private String callMojangUUIDWithRetry(String playerName, int attempt) {
        try {
            if (!apiSemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                throw new MojangUnavailable("no Mojang request permit within 5s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MojangUnavailable("interrupted while waiting for a Mojang request permit");
        }
        boolean released = false;
        HttpURLConnection connection = null;
        try {
            connection = openMojangConnection(MOJANG_API_URL + playerName);
            int code = connection.getResponseCode();
            if (code == 200) {
                try (InputStreamReader reader = new InputStreamReader(connection.getInputStream())) {
                    JsonObject responseJson = JsonParser.parseReader(reader).getAsJsonObject();
                    if (responseJson == null || !responseJson.has("id")) return null;
                    circuitBreaker.recordSuccess();
                    logDebug.log("UUID retrieved from Mojang API for " + playerName + ".");
                    return addDashesToUUID(responseJson.get("id").getAsString());
                }
            } else if (code == 204 || code == 404 || code == 400) {
                // 400: a name no account can have. An answer like the two others, not a failure.
                circuitBreaker.recordSuccess();
                return null;
            } else if (code == 429 && attempt < MAX_RETRIES) {
                connection.disconnect(); connection = null;
                apiRateLimits.increment();
                long delay = RATE_LIMIT_BASE_DELAY_MS * (1L << attempt);
                logWarning.log("Mojang API rate limited for " + playerName + ", retrying in " + delay + "ms (attempt " + (attempt + 1) + "/" + MAX_RETRIES + ").");
                apiSemaphore.release(); released = true;
                try { Thread.sleep(delay); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new MojangUnavailable("interrupted while waiting to ask Mojang again");
                }
                return callMojangUUIDWithRetry(playerName, attempt + 1);
            } else {
                apiFailures.increment(); circuitBreaker.recordFailure();
                logError.log("Mojang UUID API returned " + code + " for " + playerName + ".");
                throw new MojangUnavailable("the Mojang API answered " + code);
            }
        } catch (MojangUnavailable unavailable) {
            // Counted where it was thrown, the retry's included.
            throw unavailable;
        } catch (IOException ioe) {
            apiFailures.increment(); circuitBreaker.recordFailure();
            logError.log("Network error for " + playerName + " : " + ioe.getMessage());
            throw new MojangUnavailable("network error: " + ioe.getMessage());
        } catch (Exception e) {
            apiFailures.increment(); circuitBreaker.recordFailure();
            logError.log("Unexpected error for " + playerName + " : " + e.getMessage());
            throw new MojangUnavailable("unexpected error: " + e.getMessage());
        } finally { if (connection != null) connection.disconnect(); if (!released) apiSemaphore.release(); }
    }

    private String getSkinURL(String uuid) {
        if (!circuitBreaker.allowRequest()) {
            logDebug.log("Circuit breaker OPEN, skipping Mojang skin lookup for " + uuid + ".");
            return null;
        }
        apiCalls.increment();
        return callMojangSkinWithRetry(uuid, 0);
    }

    private String callMojangSkinWithRetry(String uuid, int attempt) {
        try {
            if (!apiSemaphore.tryAcquire(5, TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        boolean released = false;
        HttpURLConnection connection = null;
        try {
            connection = openMojangConnection(MOJANG_PROFILE_API_URL + uuid);
            int code = connection.getResponseCode();
            if (code == 200) {
                try (InputStreamReader reader = new InputStreamReader(connection.getInputStream())) {
                    JsonObject response = JsonParser.parseReader(reader).getAsJsonObject();
                    if (response == null || !response.has("properties")) return null;
                    JsonArray propsArray = response.getAsJsonArray("properties");
                    for (JsonElement el : propsArray) {
                        if (!el.isJsonObject()) continue;
                        JsonObject prop = el.getAsJsonObject();
                        if (!prop.has("name") || !prop.has("value")) continue;
                        if (!"textures".equals(prop.get("name").getAsString())) continue;
                        String value = prop.get("value").getAsString();
                        String decodedValue = new String(Base64.getDecoder().decode(value));
                        JsonObject textureProperty = JsonParser.parseString(decodedValue).getAsJsonObject();
                        if (textureProperty.has("textures") && textureProperty.getAsJsonObject("textures").has("SKIN")) {
                            JsonObject skinObj = textureProperty.getAsJsonObject("textures").getAsJsonObject("SKIN");
                            if (skinObj.has("url")) {
                                circuitBreaker.recordSuccess();
                                logDebug.log("Skin texture retrieved from Mojang API for " + uuid + ".");
                                return skinObj.get("url").getAsString();
                            }
                        }
                    }
                    circuitBreaker.recordSuccess();
                    return null;
                }
            } else if (code == 429 && attempt < MAX_RETRIES) {
                connection.disconnect(); connection = null;
                apiRateLimits.increment();
                long delay = RATE_LIMIT_BASE_DELAY_MS * (1L << attempt);
                logWarning.log("Mojang API rate limited for " + uuid + ", retrying in " + delay + "ms (attempt " + (attempt + 1) + "/" + MAX_RETRIES + ").");
                apiSemaphore.release(); released = true;
                try { Thread.sleep(delay); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
                return callMojangSkinWithRetry(uuid, attempt + 1);
            } else {
                apiFailures.increment(); circuitBreaker.recordFailure();
                logError.log("Mojang profile API returned " + code + " for " + uuid + ".");
                return null;
            }
        } catch (IOException ioe) { apiFailures.increment(); circuitBreaker.recordFailure(); logError.log("Network error for " + uuid + " : " + ioe.getMessage()); return null;
        } catch (Exception e) { apiFailures.increment(); circuitBreaker.recordFailure(); logError.log("Unexpected error for " + uuid + " : " + e.getMessage()); return null;
        } finally { if (connection != null) connection.disconnect(); if (!released) apiSemaphore.release(); }
    }

    private HttpURLConnection openMojangConnection(String urlStr) throws IOException {
        URI uri = URI.create(urlStr);
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(apiTimeoutMs);
        connection.setReadTimeout(apiTimeoutMs);
        connection.setRequestProperty("User-Agent", userAgent);
        connection.setRequestMethod("GET");
        return connection;
    }

    private static String addDashesToUUID(String uuid) {
        if (uuid == null || uuid.length() != 32) return uuid;
        return uuid.substring(0, 8) + "-" + uuid.substring(8, 12) + "-" +
               uuid.substring(12, 16) + "-" + uuid.substring(16, 20) + "-" + uuid.substring(20);
    }

    /**
     * Releases the local cache layers. Call on plugin disable.
     * <p>
     * Redis is intentionally left alone: the entries belong to the cluster, not to this instance.
     * </p>
     */
    public void shutdown() {
        // Nothing waits for a lookup at shutdown: a request on its way is abandoned with its thread.
        mojangExecutor.shutdownNow();
        uuidToPlayers.synchronous().invalidateAll();
        nameToPlayers.synchronous().invalidateAll();
        mojangUUIDCache.invalidateAll();
        skinCache.invalidateAll();
        connectedTempData.clear();
        playersTempCache.invalidateAll();
    }

    // -- Metrics --

    public long getMojangCacheHits() { return mojangCacheHits.longValue(); }
    public long getMojangCacheMisses() { return mojangCacheMisses.longValue(); }
    public long getSkinCacheHits() { return skinCacheHits.longValue(); }
    public long getSkinCacheMisses() { return skinCacheMisses.longValue(); }
    public long getApiCalls() { return apiCalls.longValue(); }
    public long getApiFailures() { return apiFailures.longValue(); }
    public long getDbReads() { return dbReads.longValue(); }
    public long getDbWrites() { return dbWrites.longValue(); }
    public long getApiRateLimits() { return apiRateLimits.longValue(); }
    public MojangCircuitBreaker getCircuitBreaker() { return circuitBreaker; }
    public LoadingCache<String, String> mojangUUIDCache() { return mojangUUIDCache; }
    public LoadingCache<String, String> skinCache() { return skinCache; }
    /** @return The L1 cache hit rate (0.0 to 1.0) for UUID-based lookups. */
    public double getL1HitRate() { return uuidToPlayers.synchronous().stats().hitRate(); }
    /** @return The estimated number of entries in the L1 UUID cache. */
    public long getL1Size() { return uuidToPlayers.synchronous().estimatedSize(); }

    // -- Player getters --
    // The *Sync getters read L1 and nothing else. The others never block: an L1 hit comes back as a
    // future already completed, so a callback chained on it runs at once on the calling thread; on a
    // miss the future completes on a pool thread, once Redis or the database has answered.

    //
    // A lookup the database could not answer is not cached (Caffeine drops a failed load, and the next
    // lookup asks again), but these getters still answer it as "no such player", as they always have:
    // the plugins built on XCore chain on them without handling a failure. loadPlayer() is the one
    // that lets the failure through, so that a login can tell the two apart.

    public CompletableFuture<Optional<P>> getPlayer(UUID playerId) { return orEmpty(uuidToPlayers.get(playerId)); }
    public CompletableFuture<Map<UUID, Optional<P>>> getPlayers(List<UUID> playerIds) {
        return uuidToPlayers.getAll(playerIds).exceptionally(error -> {
            Map<UUID, Optional<P>> none = new java.util.HashMap<>();
            for (UUID id : playerIds) none.put(id, Optional.empty());
            return none;
        });
    }
    public Optional<P> getPlayerSync(UUID playerId) { Optional<P> p = uuidToPlayers.synchronous().getIfPresent(playerId); return p == null ? Optional.empty() : p; }
    public CompletableFuture<Optional<P>> getPlayer(String playerName) { return orEmpty(nameToPlayers.get(playerName.toLowerCase())); }

    /** A lookup that failed, answered as empty for the callers that expect no failure. */
    private CompletableFuture<Optional<P>> orEmpty(CompletableFuture<Optional<P>> lookup) {
        if (lookup.isDone() && !lookup.isCompletedExceptionally()) return lookup;
        return lookup.exceptionally(error -> Optional.empty());
    }
    public Optional<P> getPlayerSync(String playerName) { Optional<P> p = nameToPlayers.synchronous().getIfPresent(playerName.toLowerCase()); return p == null ? Optional.empty() : p; }

    // -- Temp data --

    /**
     * Returns or creates the temporary session data for a player.
     *
     * @param playerId The player's server UUID.
     * @return The {@link PlayerTempData} instance (never null).
     */
    public PlayerTempData getTempPlayerData(UUID playerId) {
        PlayerTempData held = connectedTempData.get(playerId);
        return held != null ? held : playersTempCache.get(playerId);
    }

    /**
     * Keeps a player's temporary data for as long as they are connected.
     *
     * <p>The cache drops an entry five minutes after it was last read. Menus keep their state in
     * it — the target of a punish menu, the listing being confirmed, the task that makes a button
     * blink — and nothing reads it while a menu simply sits open: after five minutes the buttons
     * found an empty object and did nothing, and the blink task could never be cancelled again. The
     * session start used for play time went the same way. Called at join; the entry goes at quit.</p>
     *
     * @param playerId The player's server UUID.
     */
    public void holdTempPlayerData(UUID playerId) {
        connectedTempData.computeIfAbsent(playerId, playersTempCache::get);
    }

    /**
     * Removes temporary session data for a player from cache.
     *
     * @param playerId The player's server UUID.
     * @return {@code true} if the data was removed.
     */
    public boolean removePlayerTempDataFromCache(UUID playerId) {
        // invalidate() retire l'entrée de façon synchrone : la relire pour s'en assurer était un
        // second passage dans le cache, sur le thread de jeu, pour une réponse déjà connue.
        connectedTempData.remove(playerId);
        playersTempCache.invalidate(playerId);
        return true;
    }

    // -- Load player (pre-login) --

    /**
     * Loads a player into cache by UUID and cross-populates the name cache.
     * <p>
     * Uses a single UUID-based lookup (L1 &rarr; Redis &rarr; DB) and then puts the
     * result into the name cache as well, avoiding a redundant name-based DB query.
     * Returns a future so the caller can chain creation logic for new players.
     * </p>
     *
     * @param playerId   The player's server UUID.
     * @param playerName The player's name.
     * @return A future resolving to the loaded player data, or empty if not found.
     */
    public CompletableFuture<Optional<P>> loadPlayer(UUID playerId, String playerName) {
        logDebug.log("Pre-login cache load triggered for " + playerName + " (" + playerId + ").");
        return uuidToPlayers.get(playerId).thenApply(opt -> {
            // Cross-populate the name cache from the UUID result
            if (opt != null && opt.isPresent()) {
                String name = nameExtractor.apply(opt.get()).toLowerCase();
                nameToPlayers.synchronous().put(name, opt);
                // Also populate by the join-time name if different (name change)
                String joinKey = playerName.toLowerCase();
                if (!name.equals(joinKey)) {
                    nameToPlayers.synchronous().put(joinKey, opt);
                }
            }
            return opt == null ? Optional.empty() : opt;
        });
    }

    // -- Builder --

    /**
     * Creates a new builder for {@link PlayerCache}.
     *
     * @param <P> The player data type.
     * @return A new builder.
     */
    public static <P> Builder<P> builder() {
        return new Builder<>();
    }

    /**
     * Fluent builder for {@link PlayerCache}.
     *
     * @param <P> The player data type.
     */
    public static class Builder<P> {
        private Executor executor;
        private JedisPool jedisPool;
        private int redisTTL = 3600;
        private int maxCacheSize = 10_000;
        private int cacheTTLMinutes = 30;
        private int mojangCacheSize = 10_000;
        private int maxApiConcurrency = 5;
        private int apiTimeoutMs = 5000;
        private int cbThreshold = 5;
        private int cbOpenMinutes = 5;
        private String userAgent = "XCore/1.0";
        private Function<P, String> serializer;
        private Function<String, P> deserializer;
        private Function<P, UUID> uuidExtractor;
        private Function<P, String> nameExtractor;
        private Function<String, CompletableFuture<Optional<P>>> findByUuidAsync;
        private Function<String, CompletableFuture<Optional<P>>> findByNameAsync;
        private Function<List<String>, CompletableFuture<Map<String, Optional<P>>>> findByUuidsAsync;
        private LogCallback logDebug;
        private LogCallback logWarning;
        private LogCallback logError;

        public Builder<P> executor(Executor executor) { this.executor = executor; return this; }
        public Builder<P> jedisPool(JedisPool jedisPool) { this.jedisPool = jedisPool; return this; }
        public Builder<P> redisTTL(int redisTTL) { this.redisTTL = redisTTL; return this; }
        public Builder<P> maxCacheSize(int maxCacheSize) { this.maxCacheSize = maxCacheSize; return this; }
        public Builder<P> cacheTTLMinutes(int cacheTTLMinutes) { this.cacheTTLMinutes = cacheTTLMinutes; return this; }
        public Builder<P> mojangCacheSize(int mojangCacheSize) { this.mojangCacheSize = mojangCacheSize; return this; }
        public Builder<P> maxApiConcurrency(int maxApiConcurrency) { this.maxApiConcurrency = maxApiConcurrency; return this; }
        public Builder<P> apiTimeoutMs(int apiTimeoutMs) { this.apiTimeoutMs = apiTimeoutMs; return this; }
        public Builder<P> circuitBreaker(int threshold, int openMinutes) { this.cbThreshold = threshold; this.cbOpenMinutes = openMinutes; return this; }
        public Builder<P> userAgent(String userAgent) { this.userAgent = userAgent; return this; }
        public Builder<P> serializer(Function<P, String> serializer) { this.serializer = serializer; return this; }
        public Builder<P> deserializer(Function<String, P> deserializer) { this.deserializer = deserializer; return this; }
        public Builder<P> uuidExtractor(Function<P, UUID> uuidExtractor) { this.uuidExtractor = uuidExtractor; return this; }
        public Builder<P> nameExtractor(Function<P, String> nameExtractor) { this.nameExtractor = nameExtractor; return this; }
        public Builder<P> findByUuidAsync(Function<String, CompletableFuture<Optional<P>>> fn) { this.findByUuidAsync = fn; return this; }
        public Builder<P> findByNameAsync(Function<String, CompletableFuture<Optional<P>>> fn) { this.findByNameAsync = fn; return this; }
        public Builder<P> findByUuidsAsync(Function<List<String>, CompletableFuture<Map<String, Optional<P>>>> fn) { this.findByUuidsAsync = fn; return this; }
        public Builder<P> logDebug(LogCallback cb) { this.logDebug = cb; return this; }
        public Builder<P> logWarning(LogCallback cb) { this.logWarning = cb; return this; }
        public Builder<P> logError(LogCallback cb) { this.logError = cb; return this; }

        /**
         * Builds the {@link PlayerCache}.
         *
         * @return A new {@link PlayerCache}.
         * @throws IllegalStateException if required fields are missing.
         */
        public PlayerCache<P> build() {
            if (executor == null) throw new IllegalStateException("PlayerCache requires an executor.");
            if (serializer == null) throw new IllegalStateException("PlayerCache requires a serializer.");
            if (deserializer == null) throw new IllegalStateException("PlayerCache requires a deserializer.");
            if (uuidExtractor == null) throw new IllegalStateException("PlayerCache requires a uuidExtractor.");
            if (nameExtractor == null) throw new IllegalStateException("PlayerCache requires a nameExtractor.");
            if (findByUuidAsync == null) throw new IllegalStateException("PlayerCache requires findByUuidAsync.");
            if (findByNameAsync == null) throw new IllegalStateException("PlayerCache requires findByNameAsync.");
            return new PlayerCache<>(this);
        }
    }
}
