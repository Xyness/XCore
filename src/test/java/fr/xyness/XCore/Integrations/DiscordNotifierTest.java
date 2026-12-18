package fr.xyness.XCore.Integrations;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/** The wait read from a 429, which decides when a rate limited webhook is tried again. */
class DiscordNotifierTest {

    private static final String BODY = "{\"message\": \"You are being rate limited.\", \"retry_after\": %s, \"global\": false}";

    /** When the answers below arrive: Wednesday 21 October 2026, 07:00:00 GMT. */
    private static final long NOW = Instant.parse("2026-10-21T07:00:00Z").toEpochMilli();

    private static final long HOUR = 3_600_000L;

    /** The wait read from a Retry-After header and a body, with no X-RateLimit-Reset-After. */
    private static long wait(String retryAfter, String body) {
        return DiscordNotifier.retryAfterMillis(retryAfter, body, null, NOW);
    }

    @Test
    void headerInSeconds() {
        assertEquals(2_000L, wait("2", null));
        assertEquals(65_000L, wait("65", null));
    }

    @Test
    void anHourIsAnHour() {
        // Discord or Cloudflare blocking the address after too many bad requests. This was read as 3.6
        // seconds, and the webhook was tried again every few seconds.
        assertEquals(HOUR, wait("3600", null));
        assertEquals(HOUR, wait(null, BODY.formatted("3600")));
        assertEquals(3_466_500L, wait(null, BODY.formatted("3466.5")));
    }

    @Test
    void largeNumbersAreSecondsToo() {
        // Above 1000 was taken for milliseconds: no answer gives milliseconds.
        assertEquals(1_001_000L, wait("1001", null));
        assertEquals(1_200_000L, wait(null, BODY.formatted("1200")));
    }

    @Test
    void headerComesFirst() {
        assertEquals(3_000L, wait("3", BODY.formatted("10.5")));
        assertEquals(3_000L, DiscordNotifier.retryAfterMillis("3", BODY.formatted("10.5"), "7", NOW));
    }

    @Test
    void bodyWhenTheHeaderIsMissingOrNotANumber() {
        assertEquals(1_500L, wait(null, BODY.formatted("1.5")));
        assertEquals(2_250L, wait("soon", BODY.formatted("2.25")));
        assertEquals(4_000L, wait(" ", BODY.formatted("\"4\"")));
        // The body comes before X-RateLimit-Reset-After.
        assertEquals(64_570L, DiscordNotifier.retryAfterMillis(null, BODY.formatted("64.57"), "30", NOW));
    }

    @Test
    void resetAfterWhenNothingElseSays() {
        assertEquals(64_570L, DiscordNotifier.retryAfterMillis(null, null, "64.57", NOW));
        assertEquals(2_500L, DiscordNotifier.retryAfterMillis("soon",
                "{\"message\": \"You are being rate limited.\"}", "2.5", NOW));
        assertEquals(HOUR, DiscordNotifier.retryAfterMillis(null, null, "3600", NOW));
    }

    @Test
    void headerAsADate() {
        assertEquals(28 * 60_000L, wait("Wed, 21 Oct 2026 07:28:00 GMT", null));
        // Like a number, a date comes before the body.
        assertEquals(90_000L, wait("Wed, 21 Oct 2026 07:01:30 GMT", BODY.formatted("10")));
        // Already passed: the shortest wait.
        assertEquals(1_000L, wait("Wed, 21 Oct 2026 06:59:00 GMT", BODY.formatted("10")));
        // Not a date, or one too far away to count: as if there were no header.
        assertEquals(10_000L, wait("Wed, 32 Oct 2026 07:28:00 GMT", BODY.formatted("10")));
        assertEquals(5_000L, wait("21/10/2026 07:28", null));
        assertEquals(5_000L, wait("21 Oct 999999999 07:28:00 GMT", null));
    }

    @Test
    void fiveSecondsWhenNothingSays() {
        assertEquals(5_000L, wait(null, null));
        assertEquals(5_000L, wait(null, "<html><body>429 Too Many Requests</body></html>"));
        assertEquals(5_000L, wait(null, "{\"message\": \"You are being rate limited.\"}"));
        assertEquals(5_000L, wait("-1", BODY.formatted("null")));
        assertEquals(5_000L, wait("Infinity", null));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis(null, null, "later", NOW));
        assertEquals(5_000L, DiscordNotifier.retryAfterMillis(null, null, "-3", NOW));
    }

    @Test
    void neverUnderOneSecondNorOverOneHour() {
        assertEquals(1_000L, wait("0", null));
        assertEquals(1_000L, wait(null, BODY.formatted("0.25")));
        assertEquals(1_000L, DiscordNotifier.retryAfterMillis(null, null, "0.1", NOW));
        assertEquals(HOUR, wait("3601", null));
        assertEquals(HOUR, wait("86400", null));
        assertEquals(HOUR, wait(null, BODY.formatted("1e12")));
        assertEquals(HOUR, DiscordNotifier.retryAfterMillis(null, null, "7200", NOW));
        assertEquals(HOUR, wait("Thu, 22 Oct 2026 07:00:00 GMT", null));
    }
}
