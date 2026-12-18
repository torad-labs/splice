package splice.client.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.StatePaths
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.PathProbe
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

public const val MCP_SERVICE_PROVENANCE_KEY: String = "provenance"
public const val MCP_REGISTERED_SERVICE: String = "registered_service"

private const val SERVICE_SUFFIX = ".json"

public object McpServiceNames {
    // A single config key, file stem and literal /mcp/ path segment, including in a backup filename.
    private val safe = Regex("[A-Za-z0-9_][A-Za-z0-9_-]{0,127}")

    public fun valid(name: String): Boolean = safe.matches(name)
}

/** The launch and native destination come from the same read of one installation. */
public data class RegisteredMcpService(val server: McpPlannedServer, val codexHome: String?) {
    public fun input(): McpServerInput = McpServerInput(server.name, server.entry, server.provenance)
}

/** Only installed service records can grant fixed-cwd sharing. A client declaration of the same name cannot. */
public class McpServiceRegistry(
    home: Path,
    private val env: EnvReader = EnvReader(System::getenv),
    paths: StatePaths = StatePaths(envReader = env, homeDir = home),
) {
    private val directory = paths.stateDir.resolve("mcp-services")
    private val projectDirectory = paths.projectServices
    private val json = SourceJson()
    private val compatibility = LegacyMcpServices(home, env)

    public fun file(name: String): Path {
        require(McpServiceNames.valid(name)) { "Invalid MCP service name" }
        return directory.resolve("$name.json")
    }

    public fun registration(name: String): JsonObject = json.topLevel(file(name))

    /** Re-enumerate on each read so installs and removals are visible without restarting the daemon. */
    public fun files(): List<Path> = candidates(PathProbe.entries(directory))

    private fun candidates(paths: List<Path>, strict: Boolean = false): List<Path> = paths.filter { path ->
        val leaf = path.fileName.toString()
        leaf.endsWith(SERVICE_SUFFIX) && McpServiceNames.valid(leaf.removeSuffix(SERVICE_SUFFIX)) &&
            regular(path, strict)
    }.sorted()

    private fun regular(path: Path, strict: Boolean): Boolean {
        // Legacy installations could already be linked. New names must be records in the service directory.
        val legacy = path.fileName.toString().removeSuffix(SERVICE_SUFFIX) in McpServiceCompatibility.names
        if (!strict) return if (legacy) Files.isRegularFile(path) else Files.isRegularFile(path, NOFOLLOW_LINKS)
        val attribute = "basic:isRegularFile"
        return if (legacy) {
            Files.getAttribute(path, attribute) == true
        } else {
            Files.getAttribute(path, attribute, NOFOLLOW_LINKS) == true
        }
    }

    public fun read(): List<RegisteredMcpService> = snapshot(files(), strict = false, declared = null)

    public fun inputs(): List<McpServerInput> = read().map { it.input() }

    /** A trusted [folder]'s own records under `.splice/mcp-services`, in the same format. Each keeps a fixed working
     *  directory: its `cwd`, resolved against [folder], or [folder] itself, so the hub runs one copy per server and
     *  folder. Only the caller decides the folder is trusted; nothing here reads a grant. */
    public fun project(folder: Path): List<McpPlannedServer> =
        candidates(PathProbe.entries(folder.resolve(projectDirectory))).mapNotNull { path ->
            val name = path.fileName.toString().removeSuffix(SERVICE_SUFFIX)
            val entry = (json.topLevel(path)["server"] as? JsonObject)?.takeIf(::runnable) ?: return@mapNotNull null
            val cwd = JsonScalars.str(entry, "cwd")?.let(folder::resolve) ?: folder
            val local = JsonScalars.str(entry, "type") != "http"
            val fixed = if (local) JsonObject(entry + ("cwd" to JsonPrimitive(cwd.normalize().toString()))) else entry
            val provenance = McpServerProvenance.REGISTERED_SERVICE
            McpPlannedServer(name, McpPlanScope.PROJECT, path, fixed, provenance = provenance)
        }

    private fun runnable(entry: JsonObject): Boolean = when (JsonScalars.str(entry, "type")) {
        null, "stdio" -> !JsonScalars.str(entry, "command").isNullOrBlank()
        "http" -> !JsonScalars.str(entry, "url").isNullOrBlank()
        else -> false
    }

    /** A sync may prune a missing service, so an unreadable directory or record is not an empty source. */
    public fun strictInputs(declared: JsonObject): List<McpServerInput> {
        val paths = try {
            if (Files.notExists(directory, NOFOLLOW_LINKS)) {
                emptyList()
            } else {
                Files.list(directory).use { candidates(it.toList(), strict = true) }
            }
        } catch (failure: UncheckedIOException) {
            throw IOException("Could not enumerate MCP services", failure)
        }
        return snapshot(paths, strict = true, declared = declared).map { it.input() }
    }

    private fun record(path: Path, strict: Boolean): JsonObject {
        if (!strict) return json.topLevel(path)
        return JsonScalars.objectOrNull(Json, Files.readString(path))
            ?: throw IOException("Malformed MCP service record: ${path.fileName}")
    }

    private fun snapshot(paths: List<Path>, strict: Boolean, declared: JsonObject?): List<RegisteredMcpService> {
        val records = paths.associate { path ->
            path.fileName.toString().removeSuffix(SERVICE_SUFFIX) to record(path, strict)
        }
        val names = records.keys + McpServiceCompatibility.names
        return names.mapNotNull { name ->
            val record = records[name] ?: JsonObject(emptyMap())
            val saved = installed(name, record)
            val invalid = saved == null && registered(record)
            if (strict && invalid) throw IOException("Invalid MCP service record: $name")
            val server = saved ?: compatibility.fallback(name, declared)
            server?.let {
                val home = JsonScalars.str(record, "codex_home") ?: McpServiceCompatibility.codexHome(name, env)
                RegisteredMcpService(it, home)
            }
        }
    }

    private fun registered(record: JsonObject): Boolean =
        JsonScalars.str(record, MCP_SERVICE_PROVENANCE_KEY) == MCP_REGISTERED_SERVICE

    private fun installed(name: String, record: JsonObject): McpPlannedServer? {
        val registered = registered(record)
        if (!registered && name !in McpServiceCompatibility.names) return null
        val entry = record["server"] as? JsonObject ?: return null
        val provenance = if (registered) McpServerProvenance.REGISTERED_SERVICE else McpServerProvenance.CLIENT
        return if (runnable(entry)) {
            McpPlannedServer(name, McpPlanScope.USER, file(name), entry, provenance = provenance)
        } else {
            null
        }
    }
}
