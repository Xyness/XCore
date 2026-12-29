package fr.xyness.XCore.Testing;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;

import javax.sql.DataSource;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import com.zaxxer.hikari.HikariDataSource;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.API.DatabaseType;
import fr.xyness.XCore.Utils.Logger;
import fr.xyness.XCore.Utils.SchedulerAdapter;

/**
 * Stand-ins for what XCore's classes ask the server for: the plugin, the Bukkit server, the pool.
 *
 * <p>The build runs each test class in its own JVM: the Bukkit server installed here is a
 * singleton, and stays for the whole class.</p>
 */
public final class Fakes {

    private static Server server;

    private Fakes() {}

    /** A Bukkit server that answers nothing, installed once per JVM. */
    public static synchronized Server bukkit() {
        if (server == null) {
            Server mock = mock(Server.class);
            when(mock.getLogger()).thenReturn(java.util.logging.Logger.getLogger("TestServer"));
            when(mock.getConsoleSender()).thenReturn(mock(ConsoleCommandSender.class));
            when(mock.getPluginManager()).thenReturn(mock(PluginManager.class));
            // Set straight into the field: setServer also prints the build information, which a
            // test run does not have.
            try {
                java.lang.reflect.Field field = Bukkit.class.getDeclaredField("server");
                field.setAccessible(true);
                field.set(null, mock);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            server = mock;
        }
        return server;
    }

    /** An SQLite file that waits for a lock instead of failing, as XCore's pool does. */
    public static SQLiteDataSource sqlite(Path file) {
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(15_000);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + file);
        return ds;
    }

    /** A Hikari pool in name, handing out the connections of another data source. */
    public static HikariDataSource pool(DataSource source) {
        HikariDataSource pool = mock(HikariDataSource.class);
        try {
            when(pool.getConnection()).thenAnswer(invocation -> source.getConnection());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return pool;
    }

    /** Runs statements, for setting a table up. */
    public static void exec(DataSource source, String... sql) throws SQLException {
        try (Connection conn = source.getConnection(); Statement st = conn.createStatement()) {
            for (String line : sql) st.execute(line);
        }
    }

    /** A configuration read from YAML text. */
    public static YamlConfiguration yaml(String text) {
        YamlConfiguration config = new YamlConfiguration();
        try {
            config.loadFromString(text);
        } catch (InvalidConfigurationException e) {
            throw new IllegalArgumentException(e);
        }
        return config;
    }

    /**
     * The plugin, with what the database code asks of it: its configuration, an SQLite pool, both
     * executors, a log that records nothing, and a scheduler that runs every task on the spot.
     */
    public static XCore plugin(YamlConfiguration config, HikariDataSource pool, ExecutorService executor) {
        XCore plugin = mock(XCore.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataSource()).thenReturn(pool);
        when(plugin.getDatabaseType()).thenReturn(DatabaseType.SQLITE);
        when(plugin.getExecutor()).thenReturn(executor);
        when(plugin.getDbExecutor()).thenReturn(executor);
        when(plugin.getServerName()).thenReturn("test");
        when(plugin.logger()).thenReturn(mock(Logger.class));
        SchedulerAdapter scheduler = mock(SchedulerAdapter.class);
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(scheduler).runGlobalTask(any(Runnable.class));
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(1)).run();
            return null;
        }).when(scheduler).runEntityTask(any(Player.class), any(Runnable.class));
        doAnswer(invocation -> {
            Player player = invocation.getArgument(0);
            if (player.isOnline()) ((Runnable) invocation.getArgument(1)).run();
            else ((Runnable) invocation.getArgument(2)).run();
            return true;
        }).when(scheduler).runEntityTask(any(Player.class), any(Runnable.class), any(Runnable.class));
        when(plugin.schedulerAdapter()).thenReturn(scheduler);
        return plugin;
    }

    /**
     * A real MariaDB/MySQL database, when {@code XCORE_TEST_MYSQL} gives its JDBC URL (user and
     * password in the URL); {@code null} otherwise, and the tests that need one are skipped.
     */
    public static DataSource mysql() {
        String url = System.getenv("XCORE_TEST_MYSQL");
        if (url == null || url.isBlank()) return null;
        com.mysql.cj.jdbc.MysqlDataSource ds = new com.mysql.cj.jdbc.MysqlDataSource();
        ds.setURL(url);
        return ds;
    }

    /**
     * A real Redis, when {@code XCORE_TEST_REDIS} gives its address ({@code host:port});
     * {@code null} otherwise, and the tests that need one are skipped.
     */
    public static redis.clients.jedis.JedisPool redis() {
        String address = System.getenv("XCORE_TEST_REDIS");
        if (address == null || address.isBlank()) return null;
        String[] parts = address.split(":");
        return new redis.clients.jedis.JedisPool(parts[0], parts.length > 1 ? Integer.parseInt(parts[1]) : 6379);
    }
}
