// Decides when Antigravity (`agy`) should be synced automatically on upgrades or desktop launches
// even when `mcp-registry.json` does not yet list `agy`, while remaining strictly opt-in for users
// who have neither turned Claude Desktop on nor previously synced Splice entries into `mcp_config.json`.
package splice.app.mcp.agy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.app.cli.AdminSupport
import splice.app.mcp.McpHarnessDiscovery
import splice.client.mcp.PEER_MCP_SERVER
import splice.core.config.Knob
import splice.core.listen.McpHubPort
import splice.core.mcp.McpHarness
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.desktop.record.DesktopRecords
import splice.mcp.harness.McpEntryNormalizer
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Resolves effective auto-sync harnesses, including `agy` on Desktop-enabled or previously Splice-synced boxes. */
internal class AgyAutoSyncEligibility(
    home: Path,
    private val paths: StatePaths,
    env: EnvReader = paths.envReader,
    osName: String = System.getProperty("os.name").orEmpty(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val discovery = McpHarnessDiscovery(home, env, osName)
    private val normalizer = McpEntryNormalizer(
        setOf(McpHubPort(env).resolve(), Knob.CONTROL_PORT.count().toInt(), AdminSupport.controlPort(env)),
    )

    /** Returns [registered] plus [McpHarness.AGY] when `agy` is installed and implicitly connected. */
    fun effectiveHarnesses(registered: Set<McpHarness>): Set<McpHarness> =
        if (McpHarness.AGY in registered || !shouldImplicitlySyncAgy()) registered else registered + McpHarness.AGY

    /** True when [McpHarness.AGY] should be synced given [registered] harnesses. */
    fun shouldSyncAgy(registered: Set<McpHarness>): Boolean =
        McpHarness.AGY in effectiveHarnesses(registered)

    private fun shouldImplicitlySyncAgy(): Boolean {
        if (McpHarness.AGY !in discovery.detectedHarnesses()) return false
        return isDesktopEnabled() || agyConfigHasSpliceEntry()
    }

    private fun isDesktopEnabled(): Boolean = Cancellables.runCatchingBestEffort {
        DesktopRecords(paths.desktopFile, LogSink {}).get().on
    }.onFailure { HandledFailures.record("agy_auto_sync.desktop_record", it) }.getOrDefault(false)

    private fun agyConfigHasSpliceEntry(): Boolean {
        val servers = readAgyServers(discovery.agyConfigFile()) ?: return false
        return servers.entries.any { (name, elem) ->
            val obj = elem as? JsonObject
            obj != null && (normalizer.isSpliceLoopbackEntry(obj) || isPeerEntry(name, obj))
        }
    }

    private fun isPeerEntry(name: String, obj: JsonObject): Boolean =
        name == PEER_MCP_SERVER && normalizer.isSplicePeerEntry(obj)

    private fun readAgyServers(configFile: Path): JsonObject? {
        if (!Files.isRegularFile(configFile)) return null
        val text = try {
            Files.readString(configFile)
        } catch (failure: IOException) {
            HandledFailures.record("agy_auto_sync.read_agy_config", failure)
            return null
        }
        return JsonScalars.objectOrNull(json, text)?.get("mcpServers") as? JsonObject
    }
}
