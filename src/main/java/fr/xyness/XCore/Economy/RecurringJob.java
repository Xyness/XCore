package fr.xyness.XCore.Economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

/**
 * A job that runs every so many minutes, counted across restarts.
 *
 * <p>The economy's interest and scheduled payouts used to run on a plain timer started with the
 * server: with interest every 1440 minutes and a daily restart, it never ran at all. When a job last
 * ran is now kept in the {@code xcore_schedule} table, checked every minute, and claimed with a
 * compare-and-set ({@code UPDATE ... WHERE last_run = ?}), so that two servers sharing a name and
 * a database cannot both run the same round. A job missed for several intervals (server stopped)
 * runs once, not once per missed interval.</p>
 */
public final class RecurringJob {

    private static final String TABLE = "xcore_schedule";

    private final DataSource dataSource;
    private final String name;
    private final long intervalMillis;

    /**
     * @param dataSource     The database.
     * @param name           The job's key in the table, unique per server (include the server name).
     * @param intervalMillis How often it runs.
     */
    public RecurringJob(DataSource dataSource, String name, long intervalMillis) {
        this.dataSource = dataSource;
        this.name = name.length() > 100 ? name.substring(0, 100) : name;
        this.intervalMillis = Math.max(60_000L, intervalMillis);
    }

    /** Creates the table if it does not exist yet. Runs DDL: call it off the server thread or at start. */
    public static void createTable(DataSource dataSource) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + TABLE
                    + " (job VARCHAR(100) NOT NULL PRIMARY KEY, last_run BIGINT NOT NULL)");
        }
    }

    /**
     * Claims the round when it is due. Call it from a timer, off the server thread.
     *
     * <p>The first time a job is seen, it is recorded as having run now: it first runs one interval
     * later, as the timer did.</p>
     *
     * @param now The current time, in milliseconds.
     * @return {@code true} when the caller must run the job now.
     * @throws SQLException When the database could not be read or written.
     */
    public boolean claimIfDue(long now) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            Long last = read(c);
            if (last == null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (job, last_run) VALUES (?, ?)")) {
                    ps.setString(1, name);
                    ps.setLong(2, now);
                    ps.executeUpdate();
                } catch (SQLException duplicate) {
                    // Another server inserted it first: fine, nothing is due yet.
                }
                return false;
            }
            if (now - last < intervalMillis) return false;
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE + " SET last_run = ? WHERE job = ? AND last_run = ?")) {
                ps.setLong(1, now);
                ps.setString(2, name);
                ps.setLong(3, last);
                return ps.executeUpdate() == 1;
            }
        }
    }

    private Long read(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT last_run FROM " + TABLE + " WHERE job = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }
}
