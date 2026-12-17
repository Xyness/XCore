package fr.xyness.XCore.Integrations;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The wait read from a 429, which decides when a rate limited webhook is tried again. */
class DiscordNotifierTest {

    private static final String BODY = "{\"message\": \"You are being rate limited.\", \"retry_after\": %s, \"global\": false}";

    @Test
    void headerInSeconds() {
        assertEquals(2_000L, DiscordNotifier.retryAfterMillis("2", null));
    }

    @Test
    void headerInMillisecondsFromAProxy() {
        assertEquals(6_457L, DiscordNotifier.retryAfterMillis("6457", null));
    }

    @Test
    void headerComesFirst() {
        assertEquals(3_000L, DiscordNotifier.retryAfterMillis("3", BODY.formatted("10.5")));
    }

    @Test
    void bodyWhenTheHeaderIsMissingOrNotANumber() {
        assertEquals(1_500L, DiscordNotifier.retryAfterMillis(null, BODY.formatted("1.5")));
        assertEquals(2_250L, DiscordNotifier.retryAfterMillis("soon", BODY.formatted("2.25")));
        assertEquals(4_000L, DiscordNotifier.retryAfterMillis(" ", BODY.formatted("\"4\"")));
    }

    @Test
    void fiveSecondsWhenNeitherSays() {
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis(null, null));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis("Wed, 21 Oct 2026 07:28:00 GMT", null));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis(null, "<html><body>429 Too Many Requests</body></html>"));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis(null, "{\"message\": \"You are being rate limited.\"}"));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis("-1", BODY.formatted("null")));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis("Infinity", null));
    }

    @Test
    void neverUnderOneSecondNorOverOneMinute() {
        assertEquals(1_000L, DiscordNotifier.retryAfterMillis("0", null));
        assertEquals(1_000L, DiscordNotifier.retryAfterMillis(null, BODY.formatted("0.25")));
        assertEquals(60_000L, DiscordNotifier.retryAfterMillis("120", null));
        // 1000 is still read as seconds: only a larger number is taken for milliseconds.
        assertEquals(60_000L, DiscordNotifier.retryAfterMillis("1000", null));
    }
}
