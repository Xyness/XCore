package fr.xyness.XCore.Economy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class EconomyStatsTest {

    @Test
    void countsWaitsAndWarnsOncePerMinute() {
        EconomyStats stats = new EconomyStats();
        assertFalse(stats.vaultWait(TimeUnit.MILLISECONDS.toNanos(3), false), "fast: no warning");
        assertTrue(stats.vaultWait(TimeUnit.SECONDS.toNanos(2), false), "slow: warned");
        assertFalse(stats.vaultWait(TimeUnit.SECONDS.toNanos(2), true), "slow again within the minute: counted only");
        assertEquals(3, stats.vaultWaits());
        assertEquals(2, stats.vaultSlow());
        assertEquals(1, stats.vaultTimeouts());
        assertEquals(2000.0, stats.vaultMaxMillis(), 0.001);
        stats.unknownOnTick();
        assertEquals(1, stats.unknownBalancesOnTick());
    }
}
