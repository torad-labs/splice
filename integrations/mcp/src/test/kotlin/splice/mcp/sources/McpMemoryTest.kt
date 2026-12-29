// What the console's MCP memory says of a machine: whose copies it counts, and which sessions hold a shared one.
package splice.mcp.sources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpCensusReport
import splice.core.mcp.McpDisposition
import splice.core.mcp.McpDispositioned
import splice.core.mcp.McpRegistration
import splice.core.mcp.McpSourceKind
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

private const val DAEMON = 900L

class McpMemoryTest {
    @TempDir
    lateinit var proc: Path

    // Dec 21, 2026: 32 sessions of Claude Desktop's each ran a copy of ast-grep, and the page counted two copies.
    @Test
    fun `a session of Claude Desktop's counts as one of a terminal's does`() {
        process(DAEMON, 1, "/usr/bin/java", "java -jar splice.jar")
        process(11, 1, "/home/p/.local/share/claude/versions/2.1.354", "claude")
        process(12, 11, "/usr/bin/python3", "notes-mcp serve")
        process(21, 1, "/home/p/.config/x/Claude-3p/claude-code/2.1.354/0c55b4b22dc7/claude", "claude")
        process(22, 21, "/usr/bin/python3", "notes-mcp serve")
        process(31, 1, "/home/p/src/claude-code/run", "someone's own program")
        process(32, 31, "/usr/bin/python3", "notes-mcp serve")
        val read = measured(emptyMap(), emptyMap())
        assertEquals("2", read.getValue("claude_processes").jsonPrimitive.content)
        assertEquals("2", read.getValue("sessions").jsonPrimitive.content)
    }

    @Test
    fun `a shared server names the Desktop session under the process its launch is known by`() {
        process(DAEMON, 1, "/usr/bin/java", "java -jar splice.jar")
        process(20, 1, "/opt/seatd/seatd-pipe", "seatd-pipe --program desktop")
        process(21, 20, "/home/p/Claude-3p/claude-code/2.1.354/0c55b4b22dc7/claude", "claude")
        process(41, 1, "/home/p/.local/share/claude/versions/2.1.354", "claude")
        for (holder in listOf(51L, 52L)) {
            process(holder, 1, "/usr/bin/python3", "notes-mcp serve", "/app-mcp.slice/holder-$holder.scope")
        }
        val read = measured(
            mapOf("notes" to setOf("20", "41", "77")),
            mapOf(21L to McpSessionRef("s-desktop", "Desktop"), 41L to McpSessionRef("s-terminal", null)),
        )
        val notes = read.getValue("servers").jsonArray.single().jsonObject
        assertEquals(
            Json.parseToJsonElement(
                """[{"session_id":"s-desktop","name":"Desktop"},{"session_id":"s-terminal","name":null}]""",
            ),
            notes["held_by"],
        )
        assertEquals("2097152", notes.getValue("bytes_now").jsonPrimitive.content, "two copies of a MiB each")
        assertEquals("1048576", notes.getValue("bytes_if_shared").jsonPrimitive.content, "one of them, shared")
    }

    private fun measured(attached: Map<String, Set<String>>, sessions: Map<Long, McpSessionRef>): JsonObject {
        val entry = Json.parseToJsonElement("""{"command":"notes-mcp","args":["serve"]}""").jsonObject
        val signatures = McpSignatures({ census(entry) }, { null })
        val holders = McpHolders({ attached }, { sessions })
        val memory = McpMemory(signatures, "app-mcp.slice", holders, DAEMON, WallClock { 0L }, proc)
        return Json.parseToJsonElement(memory.json()).jsonObject
    }

    private fun census(entry: JsonObject): McpCensusReport {
        val declared = McpRegistration(McpSourceKind.GLOBAL, "notes", Path.of("/home/p/.claude.json"), null, entry)
        return McpCensusReport(listOf(McpDispositioned(declared, McpDisposition.MIGRATED, "shared")))
    }

    private fun process(pid: Long, parent: Long, exe: String, words: String, group: String = "/user.slice") {
        val dir = Files.createDirectory(proc.resolve(pid.toString()))
        Files.writeString(dir.resolve("stat"), "$pid (p) S $parent 1")
        Files.writeString(dir.resolve("cmdline"), words.replace(' ', '\u0000'))
        Files.writeString(dir.resolve("status"), "VmRSS:\t1024 kB\n")
        Files.writeString(dir.resolve("cgroup"), "0::$group\n")
        Files.createSymbolicLink(dir.resolve("exe"), Path.of(exe))
    }
}
