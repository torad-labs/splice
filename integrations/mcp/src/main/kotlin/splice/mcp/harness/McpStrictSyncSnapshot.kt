// Single-read strict snapshot of Splice's global MCP sources (`mcp-registry.json`, `~/.claude.json`,
// and registered services) used by `McpHarnessSync` and `McpHarnessAutoSync` so `~/.claude.json` is
// read at most once per sync without a TOCTOU second read that could silently collapse to empty. The
// auto-sync also wakes when another watched file changes, and then `~/.claude.json` is not read again.
package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.McpServiceRegistry
import splice.core.json.SpliceJson
import splice.core.mcp.McpHarness
import splice.core.mcp.McpServerInput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.storage.config.StatePaths
import splice.storage.io.KeptReading
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** One strict, single-read snapshot of connected harnesses and merged global MCP inputs. */
public data class McpSyncSnapshot(
    public val harnesses: Set<McpHarness>,
    public val inputs: List<McpServerInput>,
)

/** Reads `mcp-registry.json` and `~/.claude.json` strictly, failing closed on corruption or `EACCES`. */
public class McpStrictSyncSnapshot(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader = paths.envReader,
    private val registry: McpUserRegistry = McpUserRegistry(paths),
) {
    private val json = SpliceJson.ignoreUnknown
    private val claudeJson = home.resolve(".claude.json")
    private val globalServers = KeptReading(claudeJson, ::serversIn)

    public fun read(): McpSyncSnapshot {
        val regSnapshot = registry.readStrict()
        // A link whose target is gone is still a configured file: reading it fails, where "no servers" would prune.
        val absent = Files.notExists(claudeJson, LinkOption.NOFOLLOW_LINKS)
        val claudeServers = if (absent) JsonObject(emptyMap()) else globalServers.current()
        val serviceInputs = McpServiceRegistry(home, env, paths).strictInputs()
        val imported = regSnapshot.entryMap().map { (name, entry) -> McpServerInput(name, entry) }
        val declared = claudeServers.map { (name, entry) -> McpServerInput(name, entry) }
        val combined = (imported + declared + serviceInputs).associateBy(McpServerInput::name).values.toList()
        return McpSyncSnapshot(regSnapshot.harnesses, combined)
    }

    private fun serversIn(file: Path): JsonObject {
        val parsed = JsonScalars.objectOrNull(json, Files.readString(file))
            ?: throw IOException("Malformed global MCP configuration: $file")
        val servers = parsed["mcpServers"]
        return when {
            servers == null -> JsonObject(emptyMap())
            servers is JsonObject -> servers
            else -> throw IOException("Malformed mcpServers map in $file")
        }
    }
}
