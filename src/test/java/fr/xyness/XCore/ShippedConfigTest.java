package fr.xyness.XCore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

/** What a new install gets. */
class ShippedConfigTest {

    private static YamlConfiguration shipped() throws Exception {
        try (var in = ShippedConfigTest.class.getClassLoader().getResourceAsStream("config.yml")) {
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
    }

    @Test
    void dashboardListensOnThisMachineOnly() throws Exception {
        YamlConfiguration config = shipped();
        assertTrue(config.getBoolean("web-dashboard.enabled"), "kept on: Prism's dashboard reaches it locally");
        assertEquals("127.0.0.1", config.getString("web-dashboard.bind-address"));
    }

    @Test
    void newSafetyKeysAreShipped() throws Exception {
        YamlConfiguration config = shipped();
        assertTrue(config.getBoolean("refuse-login-when-data-unavailable"));
        assertEquals("auto", config.getString("migrate-premium-to-offline"));
        assertEquals("", config.getString("cross-server.secret"));
    }

    @Test
    void dashboardSharesNothingWithoutASession() throws Exception {
        YamlConfiguration config = shipped();
        assertEquals(false, config.getBoolean("web-dashboard.metrics-public", true));
        assertEquals("", config.getString("web-dashboard.cors-origin"));
        assertTrue(config.getStringList("web-dashboard.trusted-proxies").isEmpty());
    }
}
