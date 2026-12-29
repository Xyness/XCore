package fr.xyness.XCore.Database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fr.xyness.XCore.API.DatabaseType;
import fr.xyness.XCore.Testing.Fakes;

/**
 * The database code against a real MariaDB/MySQL (database-type: mysql), run when
 * {@code XCORE_TEST_MYSQL} names one: the driver (M13), the migration lock (M15), the upsert and
 * grouped conditions (F3), the indexes (F4) and the escaped search (F25).
 */
class MySqlIntegrationTest {

    private DataSource ds;
    private ExecutorService executor;

    @BeforeEach
    void setUp() throws Exception {
        ds = Fakes.mysql();
        assumeTrue(ds != null, "XCORE_TEST_MYSQL is not set");
        executor = Executors.newFixedThreadPool(4);
        Fakes.exec(ds, "DROP TABLE IF EXISTS it_homes", "DROP TABLE IF EXISTS it_players", "DROP TABLE IF EXISTS it_steps",
                "DROP TABLE IF EXISTS xcore_schema_versions");
    }

    @AfterEach
    void tearDown() {
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void theShippedDriverConnects() throws Exception {
        try (Connection conn = ds.getConnection()) {
            var meta = conn.getMetaData();
            assertEquals("9.7.0", meta.getDriverVersion().replaceAll(".*?(\\d+\\.\\d+\\.\\d+).*", "$1"));
        }
    }

    @Test
    void twoServersMigratingAtOnceApplyEachStepOnce() throws Exception {
        Fakes.exec(ds, "CREATE TABLE it_steps (v INT)");
        AtomicInteger runs = new AtomicInteger();
        Callable<Integer> migrate = () -> new SchemaMigrator(ds, DatabaseType.MYSQL, "ItLock")
                .version(1, c -> {
                    runs.incrementAndGet();
                    try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    try (Statement s = c.createStatement()) { s.execute("INSERT INTO it_steps VALUES (1)"); }
                })
                .version(2, c -> {
                    runs.incrementAndGet();
                    try (Statement s = c.createStatement()) { s.execute("INSERT INTO it_steps VALUES (2)"); }
                })
                .run();
        List<Future<Integer>> servers = new ArrayList<>();
        for (int i = 0; i < 3; i++) servers.add(executor.submit(migrate));
        for (Future<Integer> server : servers) assertEquals(2, server.get(90, TimeUnit.SECONDS));
        assertEquals(2, runs.get(), "each step ran on one server only");
        assertEquals(2, count("SELECT COUNT(*) FROM it_steps"));
    }

    @Test
    void upsertAndGroupsRunOnTheServer() throws Exception {
        Fakes.exec(ds, "CREATE TABLE it_homes (uuid VARCHAR(36), name VARCHAR(16), x INT, world VARCHAR(16),"
                + " UNIQUE KEY it_homes_key (uuid, name))");
        QueryBuilder insert = new QueryBuilder(ds, DatabaseType.MYSQL, executor, "it_homes");
        insert.insert().set("uuid", "a").set("name", "home").set("x", 1).set("world", "w").upsert("uuid", "name").executeUpdate();
        new QueryBuilder(ds, DatabaseType.MYSQL, executor, "it_homes")
                .insert().set("uuid", "a").set("name", "home").set("x", 2).set("world", "n").upsert("uuid", "name").executeUpdate();
        new QueryBuilder(ds, DatabaseType.MYSQL, executor, "it_homes")
                .insert().set("uuid", "b").set("name", "base").set("x", 3).set("world", "w").upsert("uuid", "name").executeUpdate();
        assertEquals(2, count("SELECT COUNT(*) FROM it_homes"));
        assertEquals(2, count("SELECT x FROM it_homes WHERE uuid = 'a'"), "the second write updated the row");

        // uuid = 'b' AND (world = 'n' OR x = 3): grouped, b matches; ungrouped it would also match a.
        int grouped = new QueryBuilder(ds, DatabaseType.MYSQL, executor, "it_homes").select("*")
                .where("uuid", "b").whereGroup(g -> g.where("world", "n").or().where("x", 3)).execute().size();
        assertEquals(1, grouped);
        int none = new QueryBuilder(ds, DatabaseType.MYSQL, executor, "it_homes").select("*")
                .where("uuid", "a").whereGroup(g -> g.where("world", "w").or().where("x", 3)).execute().size();
        assertEquals(0, none);
    }

    @Test
    void indexesAreCreatedOnceAndTheSearchIsLiteral() throws Exception {
        Fakes.exec(ds, "CREATE TABLE it_players (server_uuid VARCHAR(36), player_name VARCHAR(16), coins DOUBLE)",
                "INSERT INTO it_players VALUES ('1', 'Mr_Bean', 1), ('2', 'MrXBean', 2), ('3', '100%', 3)");
        try (Connection conn = ds.getConnection()) {
            SqlUtils.createIndexIfNotExists(conn, DatabaseType.MYSQL, "idx_it_players_coins", "it_players", "coins");
            SqlUtils.createIndexIfNotExists(conn, DatabaseType.MYSQL, "idx_it_players_coins", "it_players", "coins");
        }
        assertEquals(1, count("SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics"
                + " WHERE table_schema = DATABASE() AND table_name = 'it_players'"));

        assertEquals(1, like("Mr_"));
        assertEquals(1, like("0%"));
        assertEquals(2, like("Bean"));
    }

    /** The players search of the dashboard, as it is sent. */
    private int like(String search) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM it_players WHERE player_name LIKE ? ESCAPE '!'")) {
            ps.setString(1, "%" + fr.xyness.XCore.Web.WebPanelLike.escape(search) + "%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int count(String sql) throws Exception {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
