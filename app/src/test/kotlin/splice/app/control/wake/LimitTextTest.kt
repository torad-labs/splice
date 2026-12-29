package splice.app.control.wake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

class LimitTextTest {
    private val text = LimitText(ZoneId.of("UTC"))
    private val at = Instant.parse("2026-03-10T20:00:00Z").toEpochMilli()

    private fun resets(words: LimitWords?): String? = words?.resetMs?.let { Instant.ofEpochMilli(it).toString() }

    @Test
    fun `Gemini's ordinary reply is a limit only when it is nothing else`() {
        val quota = "⚠ Individual quota reached. Please upgrade your subscription to increase your limits. "
        assertEquals("2026-03-11T00:59:12Z", resets(text.reply(quota + "Resets in 4h59m12s.", at)))
        assertEquals("2026-03-12T21:00:00Z", resets(text.reply(quota + "Resets in 2d1h.", at)))
        assertEquals("2026-03-10T20:09:05Z", resets(text.reply(quota + "Resets in 9m5s.", at)))
        assertNull(text.reply("The log says: Individual quota reached. That is why the job stopped.", at))
        assertNull(text.reply("You've hit your usage limit, says the test's fixture.", at))
        assertNull(text.reply(quota + "and more. ".repeat(60), at))
    }

    @Test
    fun `Claude, Codex and splice name their limit and its reset`() {
        fun error(said: String) = resets(text.error("API error: $said", at))
        assertEquals("2026-03-11T03:00:00Z", error("You've hit your limit · resets 3am (UTC)"))
        assertEquals("2026-03-11T02:30:00Z", error("You've hit your weekly limit · resets 10:30pm (America/New_York)"))
        assertEquals("2026-03-11T00:00:00Z", error("Claude AI usage limit reached|1773187200"))
        assertEquals("2026-03-10T23:20:00Z", error("You've hit your usage limit. Try again in 3 hours 20 minutes."))
        assertEquals(
            "2026-03-14T07:00:00Z",
            error("[splice] Every codex login is at its usage limit; the first is held until Mar 14, 7:00 AM."),
        )
        assertEquals(
            "2027-01-02T02:30:00Z",
            error("[splice] claude reached its weekly limit, which resets Jan 2, 2:30 AM UTC. It retries then."),
        )
        assertEquals("2026-03-24T20:00:00Z", error("Usage limit resets in 2 weeks."))
        assertEquals("2026-03-10T23:00:00Z", error("Usage limit. Resets at 11pm"))
        assertEquals("2026-03-11T19:00:00Z", error("usage limit resets at 3pm (America/Port-au-Prince)"))
        assertEquals("2026-03-10T21:00:00Z", error("usage limit resets at 4pm (Etc/GMT+5)"))
        listOf(
            "The usage limit has been reached",
            "usage limit resets in 2 months",
            "usage limit resets in 9223372036854775808 days",
            "usage limit resets in 9223372036854775807 days",
            "usage limit resets on Foo 12 at 3pm",
            "usage limit resets at 99pm",
            "usage limit resets at 0am",
        ).forEach { assertNull(error(it), it) }
        assertNotNull(text.error("API error: The usage limit has been reached", at))
        assertNotNull(text.error("API error: You've hit your Opus limit · resets Febtember 99, 3am", at))
    }

    @Test
    fun `a burst limit, an unpaid balance, a spend limit and an outage are not plan limits`() {
        listOf(
            "This request would exceed your rate limit. Please try again later.",
            "[splice] the account has insufficient balance to pay for this turn.",
            "You've hit your spend limit",
            "Overloaded",
        ).forEach { assertNull(text.error("API error: $it", at), it) }
    }
}
