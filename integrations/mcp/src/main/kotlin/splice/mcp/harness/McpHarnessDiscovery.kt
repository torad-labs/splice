// Read-only discovery of user MCP servers across Claude Code, Claude Desktop, Antigravity (agy), and Codex.
// Never logs env vars, HTTP headers, or URL query strings. Skips circular Splice-hosted loopback entries.
package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopProfiles
import splice.core.config.Knob
import splice.core.config.UserHome
import splice.core.listen.McpHubPort
import splice.core.mcp.McpHarness
import splice.core.mcp.McpImportSource
import splice.core.mcp.PEER_MCP_SERVER
import splice.core.parse.lenientJson
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.mcp.McpRegistryRecord
import splice.storage.process.ExecutablePath
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private const val DISCOVERY_CLAUDE_JSON = ".claude.json"
private const val DISCOVERY_SERVERS_KEY = "mcpServers"
private const val AGY_GEMINI_DIR = ".gemini"
private const val AGY_BINARY = "agy"

// The folders agy keeps under ~/.gemini, which Gemini CLI does not.
private val AGY_FOLDERS = listOf("antigravity", "antigravity-cli")

/** The apps servers are taken in from, the one whose entry wins a shared name first. */
internal val importSources: List<McpImportSource> = McpImportSource.entries - McpImportSource.MANUAL

/** One MCP server discovered on disk from a harness config file. */
public data class DiscoveredMcpServer(
    public val name: String,
    public val source: McpImportSource,
    public val sourceFile: Path,
    public val entry: JsonObject,
) {
    public fun toRecord(importedAt: String): McpRegistryRecord = McpRegistryRecord(name, entry, source, importedAt)
}

/** Resolves harness config paths and reads user-declared MCP servers across Claude, agy, and Codex. */
public class McpHarnessDiscovery(
    private val home: Path,
    private val env: EnvReader = EnvReader(System::getenv),
    private val osName: String = System.getProperty("os.name").orEmpty(),
) {
    private val codexToml = CodexMcpTomlCodec()
    public val normalizer: McpEntryNormalizer by lazy {
        val state = TopologyStatePaths(env)
        val port = state.controlPort(state.onDisk())
        McpEntryNormalizer(setOf(McpHubPort(env).resolve(), Knob.CONTROL_PORT.count().toInt(), port))
    }

    public fun claudeCodeFile(): Path = home.resolve(DISCOVERY_CLAUDE_JSON)

    public fun claudeDesktopFile(): Path = DesktopProfiles(env, osName, home).discoveryFile()

    public fun agyConfigFile(): Path = home.resolve(AGY_GEMINI_DIR).resolve("config").resolve("mcp_config.json")

    public fun codexHomeDir(): Path = UserHome.codexDir(env, home)

    public fun codexConfigFile(): Path = codexHomeDir().resolve("config.toml")

    /** Harnesses whose config directories or files already exist on this machine. */
    public fun detectedHarnesses(): Set<McpHarness> = buildSet {
        if (Files.isRegularFile(claudeCodeFile()) || Files.isDirectory(home.resolve(UserHome.CLAUDE_DIR))) {
            add(McpHarness.CLAUDE)
        }
        if (agyInstalled()) add(McpHarness.AGY)
        if (Files.isDirectory(codexHomeDir()) || Files.isRegularFile(codexConfigFile())) {
            add(McpHarness.CODEX)
        }
    }

    /** Whether Antigravity's `agy` is on this machine: on PATH, or its own folder under `~/.gemini`. Gemini CLI keeps
     *  `~/.gemini` too, and the mcp_config.json there may be one an earlier sync wrote, so neither alone says agy. */
    private fun agyInstalled(): Boolean {
        val gemini = home.resolve(AGY_GEMINI_DIR)
        if (AGY_FOLDERS.any { Files.isDirectory(gemini.resolve(it)) }) return true
        return ExecutablePath().find(AGY_BINARY, env) != null
    }

    /** The harnesses whose file has a server turned on that is splice's own, as harness sync writes one. */
    public fun syncedHarnesses(): Set<McpHarness> = buildSet {
        val agy = readJsonObject(agyConfigFile())?.get(DISCOVERY_SERVERS_KEY) as? JsonObject
        val agyServers = agy?.values.orEmpty().filterIsInstance<JsonObject>().filterNot(normalizer::isDisabled)
        if (agyServers.any(normalizer::isSpliceLoopbackEntry)) add(McpHarness.AGY)
        if (codexEntries(codexConfigFile()).values.any(normalizer::isSpliceLoopbackEntry)) add(McpHarness.CODEX)
    }

    /** Discovers all user MCP servers from [sources] in priority order. */
    public fun discover(sources: List<McpImportSource> = defaultSources()): List<DiscoveredMcpServer> =
        sources.flatMap(::discoverSource)

    public fun defaultSources(): List<McpImportSource> = importSources

    private fun discoverSource(source: McpImportSource): List<DiscoveredMcpServer> = when (source) {
        McpImportSource.CLAUDE_CODE -> readJsonServers(source, claudeCodeFile(), agyShape = false)
        McpImportSource.CLAUDE_DESKTOP -> readJsonServers(source, claudeDesktopFile(), agyShape = false)
        McpImportSource.AGY -> readJsonServers(source, agyConfigFile(), agyShape = true)
        McpImportSource.CODEX -> readCodexServers(codexConfigFile())
        McpImportSource.MANUAL -> emptyList()
    }

    private fun readJsonServers(
        source: McpImportSource,
        file: Path,
        agyShape: Boolean,
    ): List<DiscoveredMcpServer> {
        val root = readJsonObject(file) ?: return emptyList()
        val servers = root[DISCOVERY_SERVERS_KEY] as? JsonObject ?: return emptyList()
        return servers.entries.mapNotNull { (name, value) ->
            if (name == PEER_MCP_SERVER) return@mapNotNull null
            val obj = value as? JsonObject ?: return@mapNotNull null
            val canonical = normalizer.normalize(obj, agyShape) ?: return@mapNotNull null
            DiscoveredMcpServer(name, source, file, canonical)
        }
    }

    /** The servers turned on in the Codex config [file], by name. */
    private fun codexEntries(file: Path): Map<String, JsonObject> {
        if (!Files.isRegularFile(file)) return emptyMap()
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("mcp_harness_discovery.read_codex_config", failure)
            return emptyMap()
        }
        return codexToml.parse(text)
    }

    private fun readCodexServers(file: Path): List<DiscoveredMcpServer> =
        codexEntries(file).entries.mapNotNull { (name, entry) ->
            if (name == PEER_MCP_SERVER || normalizer.isSpliceLoopbackEntry(entry)) {
                null
            } else {
                DiscoveredMcpServer(name, McpImportSource.CODEX, file, entry)
            }
        }

    private fun readJsonObject(file: Path): JsonObject? {
        if (!Files.isRegularFile(file)) return null
        return try {
            JsonScalars.objectOrNull(lenientJson, Files.readString(file))
        } catch (failure: IOException) {
            HandledFailures.record("mcp_harness_discovery.read_json_config", failure)
            null
        }
    }
}
