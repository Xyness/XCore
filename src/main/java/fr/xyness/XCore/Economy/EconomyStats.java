package fr.xyness.XCore.Economy;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters on the parts of the economy that answer synchronously, shown by {@code /xcore diag}.
 *
 * <p>Vault's API is synchronous: a withdrawal or a deposit made through it waits for the database
 * on the caller's thread, usually the server's (bounded at ten seconds, see
 * {@link VaultEconomyProvider}). And a balance asked on a server thread for a player this server
 * knows nothing about yet is answered 0 while it is read in the background (see
 * {@link CoinsManager#getBalance(java.util.UUID, String)}). Both are deliberate; these counters say
 * how often they happen and how long the waits are, so a slow database shows up in the report.</p>
 */
public final class EconomyStats {

    /** A Vault wait longer than this is said in the console (at most once a minute). */
    static final long SLOW_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1);

    private static final long WARN_SPACING_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(1);

    private final LongAdder vaultWaits = new LongAdder();
    private final LongAdder vaultWaitNanos = new LongAdder();
    private final AtomicLong vaultMaxNanos = new AtomicLong();
    private final LongAdder vaultSlow = new LongAdder();
    private final LongAdder vaultTimeouts = new LongAdder();
    private final LongAdder unknownOnTick = new LongAdder();
    private final AtomicLong lastWarn = new AtomicLong(System.nanoTime() - WARN_SPACING_NANOS);

    /**
     * Records one Vault wait.
     *
     * @param nanos    How long the caller waited.
     * @param timedOut Whether it ran past the bound.
     * @return {@code true} when the console should be told about this one (slow, and not said in
     *         the last minute).
     */
    public boolean vaultWait(long nanos, boolean timedOut) {
        vaultWaits.increment();
        vaultWaitNanos.add(nanos);
        vaultMaxNanos.accumulateAndGet(nanos, Math::max);
        if (timedOut) vaultTimeouts.increment();
        if (nanos < SLOW_NANOS) return false;
        vaultSlow.increment();
        long now = System.nanoTime();
        long last = lastWarn.get();
        return now - last >= WARN_SPACING_NANOS && lastWarn.compareAndSet(last, now);
    }

    /** A balance asked on a server thread was not known here: answered from nothing. */
    public void unknownOnTick() {
        unknownOnTick.increment();
    }

    public long vaultWaits() { return vaultWaits.sum(); }

    /** @return The mean Vault wait, in milliseconds. */
    public double vaultMeanMillis() {
        long n = vaultWaits.sum();
        return n == 0 ? 0 : vaultWaitNanos.sum() / 1_000_000.0 / n;
    }

    /** @return The longest Vault wait, in milliseconds. */
    public double vaultMaxMillis() { return vaultMaxNanos.get() / 1_000_000.0; }

    public long vaultSlow() { return vaultSlow.sum(); }

    public long vaultTimeouts() { return vaultTimeouts.sum(); }

    public long unknownBalancesOnTick() { return unknownOnTick.sum(); }
}
