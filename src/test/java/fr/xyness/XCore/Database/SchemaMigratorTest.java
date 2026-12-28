package fr.xyness.XCore.Database;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import fr.xyness.XCore.API.DatabaseType;

class SchemaMigratorTest {

    @TempDir
    Path folder;

    private SQLiteDataSource sqlite() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + folder.resolve("test.db"));
        return ds;
    }

    @Test
    void stepsRunOnceInOrder() throws Exception {
        SQLiteDataSource ds = sqlite();
        AtomicInteger runs = new AtomicInteger();
        SchemaMigrator first = new SchemaMigrator(ds, DatabaseType.SQLITE, "Test")
                .version(2, c -> { runs.incrementAndGet(); try (Statement s = c.createStatement()) { s.execute("INSERT INTO t VALUES (2)"); } })
                .version(1, c -> { runs.incrementAndGet(); try (Statement s = c.createStatement()) { s.execute("CREATE TABLE t (v INT)"); } });
        assertEquals(2, first.run());
        assertEquals(2, runs.get());

        SchemaMigrator again = new SchemaMigrator(ds, DatabaseType.SQLITE, "Test")
                .version(1, c -> runs.incrementAndGet())
                .version(2, c -> runs.incrementAndGet());
        assertEquals(2, again.run());
        assertEquals(2, runs.get(), "nothing applied twice");
    }

    @Test
    void aFailingStepKeepsTheVersion() throws Exception {
        SQLiteDataSource ds = sqlite();
        SchemaMigrator migrator = new SchemaMigrator(ds, DatabaseType.SQLITE, "Broken")
                .version(1, c -> { try (Statement s = c.createStatement()) { s.execute("CREATE TABLE b (v INT)"); } })
                .version(2, c -> { throw new IllegalStateException("no"); });
        assertEquals(-1, migrator.run());
        assertEquals(1, migrator.currentVersion());
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM b")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
        }
    }
}
