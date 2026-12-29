// The one place that finds and cuts statements of splice.toml: a part is taken out whole, every other line keeps its
// number and its bytes, and a table with dots in its name is still one name.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.topology.GatewayMove
import splice.core.topology.TopologyFinding
import splice.topology.toml.TomlMove

private val FILE = """
    # mine
    [daemon]
    mcp_share = true # shared
    nonsense = [
      1,
    ]

    [providers.work]
    dialect = "openai-chat"
    system_prompt = ""${'"'}
    [providers.fake]
    ""${'"'}
    [[providers.work.models]]
    id = "m"

    [projects."/home/me/my.app"]
    system_prompt = "x"

    [providers.other]
    dialect = "openai-chat"
""".trimIndent() + "\n"

class ConfigPartsTest {
    private val parts = ConfigParts(FILE)

    @Test
    fun `blanking a part keeps every other line at its number`() {
        val lines = FILE.lines()
        val cut = parts.without(listOf("providers.work")).lines()
        assertEquals(lines.size, cut.size)
        lines.indices.forEach { at ->
            val expected = if (at in 7..13 && lines[at].isNotBlank()) "" else lines[at]
            assertEquals(expected, if (expected.isEmpty()) cut[at].trim() else cut[at], "line ${at + 1}")
        }
    }

    @Test
    fun `removing a part takes its lines and leaves the comments and the neighbours`() {
        val left = parts.removed(listOf("daemon.nonsense", "projects./home/me/my.app"))
        assertEquals(FILE.replace("nonsense = [\n  1,\n]\n", "").replace(PROJECT, ""), left)
        assertEquals(FILE, parts.removed(listOf("providers.unknown")), "a part the file does not hold changes nothing")

        val quoted = "[projects.\"/a'b\"]\nsystem_prompt = \"x\"\n"
        val beside = ConfigParts(quoted + "[projects.\"/ab\"]\nsystem_prompt = \"y\"\n")
        assertEquals(quoted, beside.removed(listOf("projects./ab")), "a quote in a name is part of the name")
        assertEquals(2, beside.lineOf("projects.\"/a'b\".system_prompt"))
        assertEquals(4, beside.lineOf("projects.'/ab'.system_prompt"))

        val dotted = listOf("[providers]", "\"a.b\".dialect = \"openai-chat\"")
        val move = GatewayMove("providers.\"a.b\"", "context_window", "5", keepsSource = true)
        assertEquals(dotted + "\"a.b\".context_window = 5", TomlMove(dotted).candidate(move, null))
    }

    @Test
    fun `a finding is of the part it names, by its line, and one of the control port is of none`() {
        val project = parts.partOf(TopologyFinding("projects./home/me/my.app", "cannot be read"))
        assertEquals("projects./home/me/my.app" to 16, project?.let { it.part to it.line })
        val row = parts.partOf(TopologyFinding("providers.work.models[m]", "is no row"))
        assertEquals("providers.work", row?.part)
        assertNull(parts.partOf(TopologyFinding("daemon.control_port", "is not a number")))
        assertNull(parts.partOf(TopologyFinding("providers.fake", "is only text in a prompt")))
    }

    @Test
    fun `a line gives its statement, and a line of text inside a prompt gives the prompt`() {
        assertEquals(listOf("daemon", "nonsense"), parts.at(5)?.path)
        assertEquals(listOf("providers", "work", "system_prompt"), parts.at(11)?.path)
        assertNull(parts.at(1), "a comment states nothing")
    }
}

private const val PROJECT = "[projects.\"/home/me/my.app\"]\nsystem_prompt = \"x\"\n"
