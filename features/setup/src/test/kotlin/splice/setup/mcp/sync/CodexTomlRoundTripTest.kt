package splice.setup.mcp.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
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
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpHarnessSyncSeams
import splice.storage.config.StatePaths
import splice.topology.TopologySnapshot
import java.nio.file.Files
import java.nio.file.Path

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
}
