package splice.client.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.client.ClaudeHomes
import splice.client.Keys
import splice.core.config.StatePaths
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.PathProbe
import java.nio.file.Files
import java.nio.file.Path

public const val TEMPLE_MCP_NAME: String = "temple"
public const val TEMPLE_MCP_PROVENANCE_KEY: String = MCP_SERVICE_PROVENANCE_KEY
public const val TEMPLE_MCP_REGISTERED_SERVICE: String = MCP_REGISTERED_SERVICE

/** Legacy installation conventions are not defaults for other services. */
public object McpServiceCompatibility {
    public val names: Set<String> = setOf(TEMPLE_MCP_NAME)

    /** Only the original explicitly installed runtime was authorized to supply the Codex socket bridge.
     *  A generic install is not permission to run that service's command in place of the bridge. */
    public fun bridgeServer(services: McpServiceRegistry, target: Path): JsonObject? {
        val service = services.read().firstOrNull { it.server.name == TEMPLE_MCP_NAME } ?: return null
        val declared = service.codexHome?.let(PathProbe::spelled)?.toAbsolutePath()?.normalize()
        val matches = declared == null || declared == target.toAbsolutePath().normalize()
        return service.server.entry.takeIf {
            matches && service.server.provenance == McpServerProvenance.REGISTERED_SERVICE
        }
    }

    public fun displayName(name: String): String = if (name == TEMPLE_MCP_NAME) "Temple" else name

    public fun appUrlKey(name: String): String? = "TEMPLE_URL".takeIf { name == TEMPLE_MCP_NAME }

    public fun codexHome(name: String, env: EnvReader): String? =
        (if (name == TEMPLE_MCP_NAME) env("TEMPLE_CODEX_HOME") else null) ?: env("CODEX_HOME")
}

/** Compatibility view for callers that only want the original installation. */
public class TempleMcpEntry(
    home: Path,
    env: EnvReader = EnvReader(System::getenv),
    paths: StatePaths = StatePaths(envReader = env, homeDir = home),
) {
    internal val services = McpServiceRegistry(home, env, paths)
    public val registrationFile: Path = services.file(TEMPLE_MCP_NAME)

    public fun registration(): JsonObject = services.registration(TEMPLE_MCP_NAME)

    public fun server(): McpPlannedServer? = services.read().firstOrNull { it.server.name == TEMPLE_MCP_NAME }?.server

    public fun inputs(): List<McpServerInput> = server()?.let {
        listOf(McpServerInput(it.name, it.entry, it.provenance))
    }.orEmpty()

    public fun entries(): JsonObject = JsonObject(inputs().associate { it.name to it.entry })
}

internal class LegacyMcpServices(private val home: Path, private val env: EnvReader) {
    private val json = SourceJson()
    private val homes = ClaudeHomes(home)
    private val fallback by lazy { declaredServer(null) ?: fromEnvironment() }

    fun fallback(name: String, declared: JsonObject?): McpPlannedServer? =
        when {
            name != TEMPLE_MCP_NAME -> null
            declared == null -> fallback
            else -> declaredServer(declared) ?: fromEnvironment()
        }

    private fun declaredServer(declared: JsonObject?): McpPlannedServer? {
        val vanilla = home.resolve(Keys.CLAUDE_JSON)
        val files = (listOf(vanilla) + homes.claudeJsonFiles()).distinct()
        return files.firstNotNullOfOrNull { file ->
            val servers = if (file == vanilla && declared != null) declared else json.mcpServers(file)
            val entry = servers[TEMPLE_MCP_NAME] as? JsonObject
            entry?.takeIf(::stdio)?.let { McpPlannedServer(TEMPLE_MCP_NAME, McpPlanScope.USER, file, it) }
        }
    }

    private fun stdio(entry: JsonObject): Boolean {
        val type = JsonScalars.str(entry, "type")
        return (type == null || type == "stdio") && !JsonScalars.str(entry, "command").isNullOrBlank()
    }

    private fun fromEnvironment(): McpPlannedServer? {
        val script = env("TEMPLE_TOOLS_SERVER")?.let(PathProbe::spelled)
            ?: env("TEMPLE_ROOT")?.let(PathProbe::spelled)?.resolve("slices/screen/bin/tools-server.ts")
        if (script == null || !Files.isRegularFile(script)) return null
        val entry = buildJsonObject {
            put("command", "bun")
            put("args", JsonArray(listOf(JsonPrimitive(script.toString()))))
            env("TEMPLE_URL")?.takeIf { it.isNotBlank() }?.let { url ->
                putJsonObject("env") { put("TEMPLE_URL", url) }
            }
        }
        return McpPlannedServer(TEMPLE_MCP_NAME, McpPlanScope.USER, script, entry)
    }
}
