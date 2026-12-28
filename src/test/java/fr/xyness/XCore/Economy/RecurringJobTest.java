package fr.xyness.XCore.Economy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class RecurringJobTest {

    @TempDir
    Path folder;

    private static final long HOUR = 3_600_000L;

    @Test
    void firstRunComesOneIntervalAfterFirstSight() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + folder.resolve("s.db"));
        RecurringJob.createTable(ds);
        RecurringJob job = new RecurringJob(ds, "economy.interest@lobby", 24 * HOUR);
        long t0 = 1_000_000_000L;
        assertFalse(job.claimIfDue(t0), "recorded, not run");
        assertFalse(job.claimIfDue(t0 + 23 * HOUR));
        assertTrue(job.claimIfDue(t0 + 24 * HOUR));
        assertFalse(job.claimIfDue(t0 + 24 * HOUR + 1), "claimed once");
    }

    @Test
    void survivesARestartAndRunsOnceAfterDowntime() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + folder.resolve("r.db"));
        RecurringJob.createTable(ds);
        long t0 = 5_000_000_000L;
        new RecurringJob(ds, "economy.payout@a", HOUR).claimIfDue(t0);
        // "Restart": a new object on the same table, three intervals later.
        RecurringJob restarted = new RecurringJob(ds, "economy.payout@a", HOUR);
        assertTrue(restarted.claimIfDue(t0 + 3 * HOUR));
        assertFalse(restarted.claimIfDue(t0 + 3 * HOUR + 60_000), "not once per missed interval");
        // Another server keeps its own round.
        RecurringJob other = new RecurringJob(ds, "economy.payout@b", HOUR);
        assertFalse(other.claimIfDue(t0 + 3 * HOUR));
    }

    @Test
    void twoServersSharingANameCannotBothClaim() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + folder.resolve("c.db"));
        RecurringJob.createTable(ds);
        long t0 = 7_000_000_000L;
        RecurringJob a = new RecurringJob(ds, "economy.interest@same", HOUR);
        RecurringJob b = new RecurringJob(ds, "economy.interest@same", HOUR);
        a.claimIfDue(t0);
        boolean first = a.claimIfDue(t0 + HOUR);
        boolean second = b.claimIfDue(t0 + HOUR);
        assertTrue(first);
        assertFalse(second, "the round is already claimed");
    }
}
