package splice.app.mcp

import kotlinx.coroutines.runBlocking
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
import splice.core.mcp.McpHarness
import splice.core.mcp.McpServerInput
import splice.core.util.EnvReader
import splice.mcp.harness.CodexMcpTomlCodec
import splice.mcp.harness.CodexMcpTomlWriter
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpHarnessSyncSeams
import splice.storage.config.StatePaths
import splice.topology.TopologySnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class CodexTomlRoundTripTest {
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
    fun `offline sync refuses a linked backup directory without touching either destination`() = runBlocking {
        val before = "# unchanged\r\n[mcp_servers.one]\r\ncommand = 'old'\r\n"
        Files.writeString(file, before)
        Files.createDirectories(backups.parent)
        val other = Files.createDirectory(home.resolve("other"))
        Files.createSymbolicLink(backups, other)
        val seams = McpHarnessSyncSeams(
            codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
            bearerOverride = { "test" },
        )
        val sync = McpHarnessSync(home, paths, EnvReader { null }, seams = seams)
        val report = sync.syncInputs(setOf(McpHarness.CODEX), listOf(McpServerInput("one", entry)))
        val outcome = report.outcomes.single()
        assertFalse(outcome.ok)
        assertFalse(outcome.changed)
        assertEquals("could not update $file (IOException)", outcome.detail)
        assertEquals(before, Files.readString(file))
        assertTrue(Files.list(other).use { it.toList().isEmpty() })
    }

    @Test
    fun `a connected write failure never falls back to editing the file`() = runBlocking {
        val before = "[mcp_servers.one]\ncommand = 'old'\n"
        Files.writeString(file, before)
        val refused = "The Codex config API could not update mcp_servers."
        val seams = McpHarnessSyncSeams(
            codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Failed(refused) },
            bearerOverride = { "test" },
        )
        val sync = McpHarnessSync(home, paths, EnvReader { null }, seams = seams)
        val result = sync.syncInputs(setOf(McpHarness.CODEX), listOf(McpServerInput("one", entry))).outcomes.single()
        assertFalse(result.ok)
        assertFalse(result.changed)
        assertEquals(refused, result.detail)
        assertEquals(before, Files.readString(file))
        assertFalse(Files.exists(backups))
    }

    @Test
    fun `a broken edit cannot turn a per-session server into a hosted one`() = runBlocking {
        val config = home.resolve("splice.toml")
        Files.writeString(config, "[daemon]\nmcp_share = false\n")
        val seams = McpHarnessSyncSeams(snapshot = TopologySnapshot(config), bearerOverride = { "test" })
        val sync = McpHarnessSync(home, paths, EnvReader { null }, seams = seams)
        val inputs = listOf(McpServerInput("example", buildJsonObject { put("command", "example") }))
        val harness = setOf(McpHarness.AGY)
        val first = sync.syncInputs(harness, inputs)
        assertTrue(first.allOk)
        assertEquals(0, first.hostedCount)
        val target = home.resolve(".gemini/config/mcp_config.json")
        val before = Files.readString(target)
        Files.writeString(config, "[daemon]\nmcp_share = false\n[unfinished\n")
        val failed = sync.syncInputs(harness, inputs)
        assertFalse(failed.allOk)
        assertFalse(failed.outcomes.single().changed)
        assertEquals(0, failed.hostedCount)
        assertEquals(before, Files.readString(target))
        Files.writeString(config, "[daemon]\nmcp_share = true\n")
        assertEquals(1, sync.syncInputs(harness, inputs).hostedCount)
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
