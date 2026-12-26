package splice.core.failure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/** What a person reads when a turn runs without a field splice does not know, and when they asked for it to stop. */
class UnknownFieldsWordingTest {
    private val lines = SpliceLines()

    private val facts = LineFacts(
        "claudex",
        null,
        null,
        false,
        RequestFacts(compaction = false, firstExchange = false),
        Instant.EPOCH,
    )

    private fun refusal(fields: List<String>, table: String?): String {
        val at = Position(Moment.ADMISSION, streamBegan = false)
        val cause = FailureCause.Splice.Declined(Decline.UnknownFields(fields, table))
        return lines.ending(cause, at, ClientWire.answer(cause, at), facts).text
    }

    @Test
    fun `the line names the field and where the rest is listed`() {
        assertEquals(
            "[splice] This turn went to claudex without `foo`, because splice does not know the field or its value. " +
                "Run `splice doctor` to see what is left out.",
            lines.leftOut(listOf("foo"), facts).text,
        )
    }

    @Test
    fun `three fields are named, and past that the line says there are more`() {
        val three = lines.leftOut(listOf("a", "b", "c"), facts).text
        val four = lines.leftOut(listOf("a", "b", "c", "d"), facts).text

        assertTrue("without `a`, `b` and `c`, because splice does not know the fields or their values." in three, three)
        assertTrue("without `a`, `b`, `c` and more, because" in four, four)
    }

    @Test
    fun `the refusal names the field, the setting and the one table that holds it`() {
        assertEquals(
            "[splice] claudex refused this turn: splice does not know the request field `foo` or its value, and " +
                "leaveOutUnknownFields is off. To send such turns without it, set leaveOutUnknownFields to \"true\" " +
                "under [heads.claudex.overrides] in splice.toml, then run `splice restart`.",
            refusal(listOf("foo"), "heads.claudex.overrides"),
        )
    }

    @Test
    fun `a refusal by the value every route shares names the console and the route that change it`() {
        assertEquals(
            "[splice] claudex refused this turn: splice does not know the request field `foo` or its value, and " +
                "leaveOutUnknownFields is off. To send such turns without it, turn on \"Leave out unknown request " +
                "fields\" in the console's Settings, or send {\"leaveOutUnknownFields\":\"true\"} to PATCH " +
                "/api/config.",
            refusal(listOf("foo"), null),
        )
    }

    @Test
    fun `a refusal names every field, where the line names three`() {
        val said = refusal(listOf("a", "b", "c", "d", "e"), null)

        assertTrue("the request fields `a`, `b`, `c`, `d` and `e` or their values" in said, said)
    }

    @Test
    fun `a refusal of long names is said whole, so the way out is never cut`() {
        val long = List(3) { "x".repeat(64) }

        val said = refusal(long, "providers.codex.overrides")

        assertTrue(said.endsWith("[providers.codex.overrides] in splice.toml, then run `splice restart`."), said)
    }

    @Test
    fun `the refusal is final for the same bytes`() {
        val cause = FailureCause.Splice.Declined(Decline.UnknownFields(listOf("foo"), null))
        val answer = ClientWire.answer(cause, Position(Moment.ADMISSION, streamBegan = false))

        assertEquals(400, answer.status)
        assertEquals(false, answer.shouldRetry)
    }
}
