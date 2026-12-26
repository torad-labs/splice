package splice.mcp.harness

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class CodexMcpTomlRoundTripTest {
    @TempDir
    lateinit var home: Path

    private val paths by lazy { StatePaths(baseOverride = home.resolve("state"), homeDir = home) }
    private val backups by lazy { paths.stateDir.resolve("native-codex-config-backups") }
    private val file by lazy { Files.createDirectories(home.resolve(".codex")).resolve("config.toml") }
    private val entry = buildJsonObject {
        put("command", "run\t\"quoted\"\\tool\r\n")
        putJsonObject("env") {
            put("Z", "last")
            put("a.b", "x,#={}")
        }
    }

    @Test
    fun `offline replacement keeps unrelated bytes and restriction order and backs up only the original`() {
        val before = """
            # settings
            model = 'a#b' # mine
            notes = '''
            [mcp_servers.z]
            url = "an example, not a server"
            '''
            [mcp_servers.'a.b[1]']
            command = 'old'
            tool_timeout_sec = 42 # slow
            description = '''
            # usage
            [mcp_servers.b]
            ''' # keep
              enabled_tools = [
              'read,me',
              "write#it",
            ]
            [mcp_servers.'a.b[1]'.oauth]
            client_id = 'keep'
            [[profiles]]
            name = "work" # last
        """.trimIndent() + "\n"
        val expected = """
            # settings
            model = 'a#b' # mine
            notes = '''
            [mcp_servers.z]
            url = "an example, not a server"
            '''
            [mcp_servers.'a.b[1]'.oauth]
            client_id = 'keep'
            [[profiles]]
            name = "work" # last

            [mcp_servers."a.b[1]"]
            command = "run\t\"quoted\"\\tool\r\n"
            env = { Z = "last", "a.b" = "x,#={}" }
            tool_timeout_sec = 42 # slow
            description = '''
            # usage
            [mcp_servers.b]
            ''' # keep
            enabled_tools = [
              'read,me',
              "write#it",
            ]

            [mcp_servers.z]
            url = "https://example.invalid/#z"
        """.trimIndent() + "\n"
        val entries = mapOf("z" to buildJsonObject { put("url", "https://example.invalid/#z") }, "a.b[1]" to entry)
        Files.writeString(file, before)
        val writer = CodexMcpTomlWriter(paths)
        assertTrue(writer.sync(file, entries))
        assertEquals(expected, Files.readString(file))
        assertEquals(entry, CodexMcpTomlCodec().parse(expected)["a.b[1]"])
        assertFalse(writer.sync(file, entries))
        val backup = Files.list(backups).use { it.toList().single() }
        assertEquals(before, Files.readString(backup))
        for (path in listOf(file, backup)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        }
    }

    @Test
    fun `sync decodes escaped names once and retains comments and unrelated line endings`() {
        val prefix = "# keep\r\n[local]\r\nname = 'unchanged'\r\n"
        val section = "[mcp_servers.\"example\\u002Dserver\"]\r\ncommand = 'old'\r\n"
        val restriction = "# only allow this tool\r\nenabled_tools = ['read']\r\n"
        val codec = CodexMcpTomlCodec()
        val before = prefix + section + restriction
        val name = "example-server"
        assertEquals(setOf(name), codec.parse(before).keys)
        val after = codec.upsert(before, mapOf(name to entry))
        assertTrue(after.startsWith(prefix))
        assertTrue(after.endsWith(restriction))
        assertFalse(after.contains("command = 'old'"))
        assertEquals(mapOf(name to entry), codec.parse(after))
        assertEquals(after, codec.upsert(after, mapOf(name to entry)))
    }

    @Test
    fun `discovery keeps multiline arguments verbatim and skips only real array comments`() {
        val input = "[mcp_servers.one]\ncommand = 'run'\nargs = [\n" +
            "  '''first\n  # second, 'quoted' ''' , # comment\n" +
            "  \"\"\"\nhello\\\n    there\"\"\",\n]\n"
        val server = CodexMcpTomlCodec().parse(input).getValue("one")
        assertEquals(
            listOf("first\n  # second, 'quoted' ", "hellothere"),
            server.getValue("args").jsonArray.map { it.jsonPrimitive.content },
        )
    }
}
