// The status table: one row per provider the gateway knows, a row left out says the gateway's own reason, state
// survives NO_COLOR, and columns hold their grid. Nov 30, 2026: rewritten from the head table it was (a head's command,
// port and wrapper link) to the gateway's providers; the backend-label arms went with the label, which the gateway now
// names.
package splice.setup.status

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider

class StatusTableTest {
    private val plain = StatusTable(CliPalette(ColorDepth.NONE))

    private val signedOut = "it is signed out; sign in with `splice login kimi`"

    private fun lines(vararg providers: GatewayProvider): List<String> = plain.lines(GatewayLineup(providers.toList()))

    @Test
    fun `a provider the gateway left out says the gateway's reason and serves no models`() {
        val row = lines(GatewayProvider("kimi", "Kimi", leftOut = signedOut))[1]
        assertTrue(row.contains("left out: $signedOut"), row)
        assertFalse(row.contains("ready"), row)
        assertTrue(Regex("kimi\\s+-\\s+Kimi").containsMatchIn(row), "a left-out provider serves no models: $row")
    }

    @Test
    fun `state survives NO_COLOR, carried by the glyph rather than the tone`() {
        val (_, served, left) = lines(
            GatewayProvider("codex", "ChatGPT", servedModels = 4),
            GatewayProvider("kimi", "Kimi", leftOut = signedOut),
        )
        assertFalse(served.contains("\u001B"), "an SGR sequence reached a NO_COLOR terminal: $served")
        assertFalse(left.contains("\u001B"), left)
        assertNotEquals(
            served.trimStart().first(),
            left.trimStart().first(),
            "the two states open with the same glyph, so colour was the only carrier",
        )
        assertTrue(served.trimEnd().endsWith("ready"), served)
    }

    @Test
    fun `the action column holds its offset when provider names differ in length`() {
        val lines = lines(
            GatewayProvider("or", "OpenRouter", servedModels = 12),
            GatewayProvider("boreal-second-runtime", "OpenAI-compatible", servedModels = 1),
        )
        val (header, short, long) = lines
        assertTrue("models" in header && "12" in short, lines.joinToString("\n"))
        assertTrue(listOf(short, long).all { "ready" in it }, lines.joinToString("\n"))
        assertEquals(short.indexOf("ready"), long.indexOf("ready"), lines.joinToString("\n"))
        // ...and the labels sit over their data, not one gutter to the left of it.
        assertEquals(header.indexOf("models"), short.indexOf("12"), lines.joinToString("\n"))
    }

    @Test
    fun `a gateway that knows no provider says how to connect a plan without a failed row`() {
        val lines = plain.lines(GatewayLineup(emptyList()))
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines.first().contains("provider") && lines.first().contains("models"), lines.toString())
        assertTrue(lines.last().contains("not set up yet; connect a plan: splice setup"), lines.toString())
        assertFalse(lines.last().contains("failed", ignoreCase = true), lines.toString())
    }

    @Test
    fun `a provider with no published models is not ready`() {
        val row = lines(GatewayProvider("claude", "Claude", servedModels = 0))[1]
        assertTrue(row.contains("no models available"), row)
        assertFalse(row.contains("ready"), row)
    }

    @Test
    fun `a provider only Claude Desktop runs says where it is ready`() {
        val row = lines(GatewayProvider("antigravity", "Antigravity", desktopOnly = true, servedModels = 9))[1]
        assertTrue(row.contains("9") && row.trimEnd().endsWith("ready in Claude Desktop"), row)
    }

    @Test
    fun `a full plan window the gateway reads stays ready and says so`() {
        val full = "Plan window full (5h)"
        val row = lines(GatewayProvider("codex", "ChatGPT", servedModels = 4, quotaNote = full))[1]
        assertTrue(row.trimEnd().endsWith("ready · Plan window full (5h)"), row)
    }
}
