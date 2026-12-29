package fr.xyness.XCore.Economy;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import javax.sql.DataSource;

import fr.xyness.XCore.API.DatabaseType;
import fr.xyness.XCore.Testing.Fakes;

/**
 * Every test of {@link CoinsManagerTest} on a real MariaDB/MySQL, where the row locks and the
 * transactions are the server's own (M14, F8). Run when {@code XCORE_TEST_MYSQL} names one.
 */
class CoinsManagerMySqlTest extends CoinsManagerTest {

    @Override
    DataSource database() throws Exception {
        DataSource ds = Fakes.mysql();
        assumeTrue(ds != null, "XCORE_TEST_MYSQL is not set");
        Fakes.exec(ds, "DROP TABLE IF EXISTS players", "DROP TABLE IF EXISTS xcore_transactions");
        return ds;
    }

    @Override
    DatabaseType type() {
        return DatabaseType.MYSQL;
    }
}
