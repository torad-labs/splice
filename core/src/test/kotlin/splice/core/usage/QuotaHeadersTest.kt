// NEW: quota windows on the wire, both directions (see QuotaHeaders). The client side is pinned to
// what Claude Code reads: utilization as a 0..1 fraction, reset as epoch seconds, plus the status
// header. The upstream side covers Anthropic's unified family; vendor families live on QuotaHeaderFamily.
package splice.core.usage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.util.WallClock

class QuotaHeadersTest {
    private val now = 1_788_000_000_000L
    private val headers = QuotaHeaders(WallClock { now })

    @Test
    fun `the client sees Anthropic's own header family, fraction and epoch seconds`() {
        val snapshot = QuotaSnapshot(
            fiveHour = QuotaWindow(14.0, 1_788_010_000L, 18_000L),
            sevenDay = QuotaWindow(42.5, null, 604_800L),
        )
        val out = headers.forClient(snapshot)
        assertEquals("0.1400", out["anthropic-ratelimit-unified-5h-utilization"])
        assertEquals("1788010000", out["anthropic-ratelimit-unified-5h-reset"])
        assertEquals("0.4250", out["anthropic-ratelimit-unified-7d-utilization"])
        assertEquals(
            (now / 1000 + 604_800L).toString(),
            out["anthropic-ratelimit-unified-7d-reset"],
            "no reset: end of the window from now",
        )
        assertEquals("allowed", out["anthropic-ratelimit-unified-status"])
        assertEquals(emptyMap<String, String>(), headers.forClient(QuotaSnapshot()), "an empty snapshot sends nothing")
    }

    @Test
    fun `the on-disk codec round-trips and treats junk as no snapshot`() {
        val codec = QuotaJson()
        val snapshot = QuotaSnapshot(QuotaWindow(14.0, 1L, 18_000L), null, "pro", now)
        assertEquals(snapshot, codec.decode(codec.encode(snapshot)))
        assertNull(codec.decode("{not json"))
        assertNull(codec.decode("{}"), "no windows is no snapshot")
        val endless = """{"five_hour":{"used_percent":"Infinity"},"seven_day":{"used_percent":14.0},"updated_at":1,
            "models":[{"model":"Opus","used_percent":"NaN"},{"model":"Sonnet","used_percent":41.0}]}"""
        assertEquals(
            QuotaSnapshot(
                sevenDay = QuotaWindow(14.0, null, null),
                updatedAt = 1L,
                models = listOf(ModelQuota("Sonnet", 41.0)),
            ),
            codec.decode(endless),
            "only the readings that are numbers",
        )
    }

    // /api/usage `observed_at`: the recorded observation in the unit `resets_at` uses, and no
    // observation where the source names none — 0 is what a pre-`updated_at` file decodes to.
    @Test
    fun `the observation reads in epoch seconds, and a missing one is null, never 1970`() {
        val observed = QuotaSnapshot(QuotaWindow(14.0, 1L, 18_000L), null, "pro", now + 999)
        assertEquals(now / 1000, observed.observedAtEpochSeconds, "millis truncated to the reset's unit")
        val legacy = QuotaJson().decode("""{"five_hour":{"used_percent":14.0}}""")!!
        assertNull(legacy.observedAtEpochSeconds, "a file written before updated_at")
        assertEquals(now / 1000, RateLimitState(1000, 100, "6m0s", now).observedAtEpochSeconds)
        assertNull(RateLimitState(1000, 100, "6m0s").observedAtEpochSeconds, "a ratelimit file without updated_at")
    }

    // ---- V4-51: the refusal variant, and the byte-identity that makes adding it safe -------------

    @Test
    fun `BYTE IDENTITY - the default call writes today's family and not one member more`() {
        // The whole row rests on this. A response that passes no status must not move a single byte,
        // so the key ORDER is pinned rather than only the values: a LinkedHashMap that grew a member
        // or reordered one changes the wire just as surely as a changed value.
        val snapshot = QuotaSnapshot(
            fiveHour = QuotaWindow(14.0, 1_788_010_000L, 18_000L),
            sevenDay = QuotaWindow(42.5, 1_788_020_000L, 604_800L),
        )
        val out = headers.forClient(snapshot)
        assertEquals(
            listOf(
                "anthropic-ratelimit-unified-5h-utilization",
                "anthropic-ratelimit-unified-5h-reset",
                "anthropic-ratelimit-unified-7d-utilization",
                "anthropic-ratelimit-unified-7d-reset",
                "anthropic-ratelimit-unified-status",
            ),
            out.keys.toList(),
            "the plain -reset is OPT-IN: it must never appear on a default response",
        )
    }

    @Test
    fun `an explicit status is written even with NO window`() {
        // The one deliberate divergence from the default. A refusal has to be stated even when the
        // head tracks no window at all, because on a refusal the deadline IS the message.
        assertEquals(
            mapOf("anthropic-ratelimit-unified-status" to "rejected"),
            headers.forClient(QuotaSnapshot(), QuotaStatus.REJECTED),
        )
    }
}
