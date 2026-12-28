package fr.xyness.XCore.Cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** The cache with no Redis and a fake database. */
class PlayerCacheTest {

    record Fake(UUID id, String name) {}

    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicBoolean failing = new AtomicBoolean();
    private volatile Fake stored;

    private PlayerCache<Fake> cache() {
        return PlayerCache.<Fake>builder()
                .executor(Runnable::run)
                .serializer(f -> f.id() + ";" + f.name())
                .deserializer(s -> new Fake(UUID.fromString(s.split(";")[0]), s.split(";")[1]))
                .uuidExtractor(Fake::id)
                .nameExtractor(Fake::name)
                .findByUuidAsync(id -> {
                    reads.incrementAndGet();
                    if (failing.get()) return CompletableFuture.failedFuture(new RuntimeException("database down"));
                    Fake f = stored;
                    return CompletableFuture.completedFuture(f != null && f.id().toString().equals(id) ? Optional.of(f) : Optional.empty());
                })
                .findByNameAsync(name -> CompletableFuture.completedFuture(Optional.empty()))
                .build();
    }

    @Test
    void aFailedReadIsNotCachedAsUnknown() throws Exception {
        PlayerCache<Fake> cache = cache();
        UUID id = UUID.randomUUID();
        stored = new Fake(id, "Steve");
        failing.set(true);
        // Callers of getPlayer still get "nobody" rather than a failure, as before.
        assertEquals(Optional.empty(), cache.getPlayer(id).get(5, TimeUnit.SECONDS));
        failing.set(false);
        // The failure was not remembered: the next lookup asks the database again and finds him.
        assertEquals(Optional.of(stored), cache.getPlayer(id).get(5, TimeUnit.SECONDS));
        assertEquals(2, reads.get());
    }

    @Test
    void loginLoadLetsTheFailureThrough() {
        PlayerCache<Fake> cache = cache();
        failing.set(true);
        CompletableFuture<Optional<Fake>> load = cache.loadPlayer(UUID.randomUUID(), "Alex");
        assertThrows(ExecutionException.class, () -> load.get(5, TimeUnit.SECONDS));
    }

    @Test
    void anEmptyAnswerIsCached() throws Exception {
        PlayerCache<Fake> cache = cache();
        UUID id = UUID.randomUUID();
        assertEquals(Optional.empty(), cache.getPlayer(id).get(5, TimeUnit.SECONDS));
        assertEquals(Optional.empty(), cache.getPlayer(id).get(5, TimeUnit.SECONDS));
        assertEquals(1, reads.get());
    }

    @Test
    void updateAfterWriteServesTheNewValueLocally() {
        PlayerCache<Fake> cache = cache();
        Fake f = new Fake(UUID.randomUUID(), "Notch");
        cache.updateAfterWrite(f);
        assertTrue(cache.getPlayerSync(f.id()).isPresent());
        assertTrue(cache.getPlayerSync("notch").isPresent());
        assertEquals(0, reads.get(), "no database read for a local write");
    }

    @Test
    void invalidationDropsTheLocalCopy() throws Exception {
        PlayerCache<Fake> cache = cache();
        Fake f = new Fake(UUID.randomUUID(), "Jeb");
        stored = f;
        cache.getPlayer(f.id()).get(5, TimeUnit.SECONDS);
        cache.invalidateByUuid(f.id());
        assertFalse(cache.getPlayerSync(f.id()).isPresent());
        cache.getPlayer(f.id()).get(5, TimeUnit.SECONDS);
        assertEquals(2, reads.get(), "read again after another server's notice");
    }
}
