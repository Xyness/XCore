package fr.xyness.XCore.Web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The editor never shows a secret, and a file sent back with the placeholder keeps what is stored. */
class ConfigSecretsTest {

    /** XCore's own config, and the six plugins' when their sources sit next to XCore's. */
    private static List<Path> shippedConfigs() {
        List<Path> out = new ArrayList<>();
        out.add(Path.of("src/main/resources/config.yml"));
        for (String plugin : List.of("XAntiLag", "XAuctionHouse", "XBans", "XLogin", "XShop", "XPass")) {
            Path config = Path.of("../addons", plugin, "src/main/resources/config.yml");
            if (Files.isRegularFile(config)) out.add(config);
        }
        return out;
    }

    /** Puts a value on every key that names a secret, so the shipped files have something to hide. */
    private static String withSecrets(String yaml) {
        return yaml.replaceAll("(?m)^(\\s*[\\w-]*(?:password|secret|token|api-key|webhook)[\\w-]*:)\\s*(\"\"|'')?\\s*$",
                "$1 \"s3cr3t-value\"");
    }

    @Test
    void shippedConfigsRoundTrip() throws Exception {
        int hidden = 0;
        for (Path file : shippedConfigs()) {
            String text = withSecrets(Files.readString(file, StandardCharsets.UTF_8));
            ConfigSecrets.Masked masked = ConfigSecrets.mask(text);
            hidden += masked.hidden();
            assertFalse(masked.yaml().contains("s3cr3t-value"), file + " shows a secret");
            assertFalse(masked.yaml().contains("discord.com/api/webhooks/1"), file + " shows a webhook");
            assertEquals(text, ConfigSecrets.restore(masked.yaml(), text), file + " does not come back as it was");
        }
        assertTrue(hidden > 0, "the shipped files had secrets to hide");
    }

    @Test
    void trickyLayoutsAreHiddenAndRestored() throws Exception {
        String text = """
                # A comment that says password: hunter2
                database:
                  password: "hunter2"   # trailing comment
                  require-strong-password: false
                  pass: ''
                smtp: {host: mail.example, password: flowpass}
                tokens: [abc, def]
                discord:
                  url: https://discord.com/api/webhooks/123/abc
                notes:
                  any: https://discord.com/api/webhooks/9/zz
                api-key: |
                  line one
                  line two
                secret: first
                secret: second
                """;
        String shown = ConfigSecrets.mask(text).yaml();
        for (String secret : List.of("\"hunter2\"", "flowpass", "webhooks/123", "webhooks/9", "line one", "second")) {
            assertFalse(shown.contains(secret), "shows " + secret);
        }
        assertTrue(shown.contains("require-strong-password: false"), "a flag is not a secret");
        assertTrue(shown.contains("pass: ''"), "an empty value says nothing is set");
        assertTrue(shown.contains("# A comment that says password: hunter2"), "comments are kept as written");
        assertEquals(text, ConfigSecrets.restore(shown, text));
    }

    @Test
    void aChangedValueIsKeptAndAMovedPlaceholderRefused() throws Exception {
        String text = "database:\n  host: localhost\n  password: hunter2\n";
        String shown = ConfigSecrets.mask(text).yaml();
        assertTrue(shown.contains(ConfigSecrets.PLACEHOLDER));

        String edited = shown.replace("localhost", "db.local");
        assertEquals("database:\n  host: db.local\n  password: hunter2\n", ConfigSecrets.restore(edited, text));

        String typed = shown.replace("\"" + ConfigSecrets.PLACEHOLDER + "\"", "newpass");
        assertEquals("database:\n  host: localhost\n  password: newpass\n", ConfigSecrets.restore(typed, text));

        String moved = shown.replace("database:", "storage:");
        assertThrows(ConfigSecrets.Refused.class, () -> ConfigSecrets.restore(moved, text));
    }

    @Test
    void aFileWithoutSecretsIsServedUnchanged() throws Exception {
        String text = "enabled: true\nlimit: 5\nworlds: [world, nether]\n";
        ConfigSecrets.Masked masked = ConfigSecrets.mask(text);
        assertEquals(text, masked.yaml());
        assertEquals(0, masked.hidden());
    }
}
