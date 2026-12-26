// desktop-full (df-features): `splice desktop` says what of Claude Desktop works on splice in the mode Desktop is in, a
// line per feature with its state and, where it is not plainly working, why.
package splice.setup.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput

class DesktopSaidTest {
    private val features = """[
        {"name":"fast mode","mode":"standard","state":"unknown","reason":"the live test has not settled it"},
        {"name":"fast mode","mode":"app","state":"unavailable","reason":"Claude Desktop turns fast mode off"},
        {"name":"MCP","mode":"standard","state":"works","reason":null},
        {"name":"MCP","mode":"app","state":"works","reason":null}
    ]"""

    private fun said(mode: String): List<String> {
        val lines = mutableListOf<String>()
        val state = Json.parseToJsonElement("""{"mode":"$mode","door":"d","features":$features}""").jsonObject
        DesktopSaid(TerminalOutput { lines += it }).state(state)
        return lines.dropWhile { !it.startsWith("Features") }.takeWhile { !it.startsWith("Last turn") }
    }

    @Test
    fun `the features said are the mode Desktop is in, standard's while it is not in app mode`() {
        assertEquals(
            listOf(
                "Features (app mode):",
                "  fast mode: unavailable (Claude Desktop turns fast mode off)",
                "  MCP: works",
            ),
            said("app"),
        )
        assertEquals(
            listOf(
                "Features (standard mode):",
                "  fast mode: unknown (the live test has not settled it)",
                "  MCP: works",
            ),
            said("off"),
        )
    }

    @Test
    fun `the MCP servers Desktop has are said, and that they wait for a reopen while they do`() {
        fun said(loaded: Boolean): String {
            val lines = mutableListOf<String>()
            val servers = """"mcp_servers":["notes","exa"],"mcp_servers_loaded":$loaded"""
            DesktopSaid(TerminalOutput { lines += it }).state(Json.parseToJsonElement("{$servers}").jsonObject)
            return lines.single { it.startsWith("MCP servers") }
        }
        assertEquals("MCP servers: notes, exa", said(loaded = true))
        assertEquals(
            "MCP servers: notes, exa (changed since Claude Desktop last started; quit and reopen it to load them)",
            said(loaded = false),
        )
    }

    // desktop-remote-door: on another machine's door, `splice desktop` names that machine and its door, and lists none
    // of this machine's models, which are not what Claude (Splice) runs on.
    @Test
    fun `Claude (Splice) on another machine's door is said as that machine's, with none of this one's models`() {
        val lines = mutableListOf<String>()
        val state = Json.parseToJsonElement(
            """{"mode":"side_by_side","mode_said":"on: Claude (Splice) gateway mode on devbox's door at """ +
                """http://devbox.lan:3097/door","door":"http://127.0.0.1:3096/door","features":$features,""" +
                """"models":[{"model":"m","label":"M","provider":"p"}],""" +
                """"remote_door":{"url":"http://devbox.lan:3097/door","machine":"devbox"}}""",
        ).jsonObject
        DesktopSaid(TerminalOutput { lines += it }).state(state)
        assertEquals(
            listOf(
                "Desktop: on: Claude (Splice) gateway mode on devbox's door at http://devbox.lan:3097/door",
                "Door: http://devbox.lan:3097/door (devbox's), through this machine's relay",
                "Models: what devbox's door serves; `splice share status` there lists them",
            ),
            lines,
        )
    }
}
