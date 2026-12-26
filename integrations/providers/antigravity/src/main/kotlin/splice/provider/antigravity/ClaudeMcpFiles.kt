// NEW: agy-desktop-parity-2 (docs/specs/desktop-antigravity.md). Reads MCP servers from Claude Code's config files:
// user and project-local servers from `.claude.json`, and approved repository `.mcp.json` servers with
// `${VAR:-default}` expansion. Respects `CLAUDE_CONFIG_DIR` and `--strict-mcp-config`.
//
// A repository's servers follow the rules a Claude Code launch follows (splice.client.mcp.McpLaunchPlanner, which the
// module law keeps out of a provider's reach): every `.mcp.json` from the folder up, the nearer file winning a name,
// each server only once approved. The folder's own settings count as approval only when the person trusted the folder,
// so a cloned repository cannot approve its own servers. A server of any kind the person turned off for the folder in
// /mcp stays off.
package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The servers Claude Code's files declare for a session: the person's own, everywhere, and the folder's, which win a
 *  name over them. */
internal data class ClaudeMcpSpecs(val person: List<AgyMcpSpec>, val project: List<AgyMcpSpec>)

/** Loads Claude Code's file-based MCP server declarations for [cwd], seeded with opt-in Splice MCP registry entries. */
internal class ClaudeMcpFiles(
    cwd: Path,
    private val env: EnvReader,
    private val log: LogSink,
    private val registry: McpUserRegistry = McpUserRegistry(StatePaths(envReader = env, homeDir = UserHome.dir(env))),
) {
    private val reader = AgyMcpReader(log)

    /** The session's folder and every folder above it, nearest first. */
    private val upward: List<Path> = generateSequence(PathProbe.real(cwd)) { it.parent }.toList()

    /** The session's folder up to its git root, or the folder alone outside a repository: where Claude Code looks for
     *  the person's trust. The last one keys the project's record in `.claude.json`. */
    private val project: List<Path> =
        upward.take(upward.indexOfFirst { Files.exists(it.resolve(".git")) }.coerceAtLeast(0) + 1)

    fun load(strictMcpConfig: Boolean): ClaudeMcpSpecs {
        if (strictMcpConfig) return ClaudeMcpSpecs(emptyList(), emptyList())
        val customConfig = env(CLAUDE_CONFIG_ENV)?.takeIf(String::isNotBlank)?.let(Path::of)
        val claudeJsonDir = customConfig ?: UserHome.dir(env)
        val settingsDir = customConfig ?: UserHome.claudeDir(env)
        val claudeJson = readJson(claudeJsonDir.resolve(".claude.json"))
        val projects = claudeJson?.get("projects") as? JsonObject ?: JsonObject(emptyMap())
        val projectEntry = projects[project.last().toString()] as? JsonObject

        val person = LinkedHashMap<String, AgyMcpSpec>()
        reader.fromConfigMap(registry.entries()).forEach { person[it.name] = it }
        reader.fromConfigMap(claudeJson?.get("mcpServers") as? JsonObject).forEach { person[it.name] = it }
        val folder = LinkedHashMap<String, AgyMcpSpec>()
        val approvals = approvalSettings(settingsDir, trusted(projects)) + listOfNotNull(projectEntry)
        approvedRepoServers(approvals).forEach { folder[it.name] = it }
        reader.fromConfigMap(projectEntry?.get("mcpServers") as? JsonObject).forEach { folder[it.name] = it }
        val off = turnedOff(person.keys + folder.keys, projectEntry)
        return ClaudeMcpSpecs((person - off).values.toList(), (folder - off).values.toList())
    }

    /** Those of [names] the person turned off for this folder in /mcp, which [projectEntry] keeps. */
    private fun turnedOff(names: Set<String>, projectEntry: JsonObject?): Set<String> {
        val off = names intersect projectEntry?.let { stringSet(it, "disabledMcpServers") }.orEmpty().toSet()
        if (off.isNotEmpty()) {
            log("[antigravity] MCP servers turned off for this folder in /mcp: ${LogSafe.list(off.toList())}\n")
        }
        return off
    }

    /** The settings files that can approve or turn off a repository's servers: the person's own, and the folder's once
     *  it is [trusted]. */
    private fun approvalSettings(settingsDir: Path, trusted: Boolean): List<JsonObject> {
        val own = project.first().resolve(UserHome.CLAUDE_DIR)
        val folders = listOf(own.resolve("settings.json"), own.resolve("settings.local.json")).filter { trusted }
        return (listOf(settingsDir.resolve("settings.json")) + folders).mapNotNull(::readJson)
    }

    /** Whether the person accepted Claude Code's trust prompt for the folder or one above it in its repository; their
     *  home folder is their own. A record can spell the folder through a link (macOS /tmp is /private/tmp), so each is
     *  read as the folder it reaches. */
    private fun trusted(projects: JsonObject): Boolean {
        if (project.first() == PathProbe.real(UserHome.dir(env))) return true
        val accepted = projects
            .filterValues { (it as? JsonObject)?.get("hasTrustDialogAccepted") == JsonPrimitive(true) }.keys
        return accepted
            .mapNotNull { key -> PathProbe.spelled(key)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved) }
            .any { it in project }
    }

    private fun approvedRepoServers(approvals: List<JsonObject>): List<AgyMcpSpec> {
        val declared = upward.asReversed().fold(emptyMap<String, JsonElement>()) { farther, dir ->
            farther + (readJson(dir.resolve(".mcp.json"))?.get("mcpServers") as? JsonObject).orEmpty()
        }
        val all = approvals.any { it["enableAllProjectMcpServers"] == JsonPrimitive(true) }
        val enabled = approvals.flatMap { stringSet(it, "enabledMcpjsonServers") }.toSet()
        val disabled = approvals.flatMap { stringSet(it, "disabledMcpjsonServers") }.toSet()
        val approved = declared.filterKeys { (all || it in enabled) && it !in disabled }
        val leftOut = declared.keys - approved.keys
        if (leftOut.isNotEmpty()) {
            val names = LogSafe.list(leftOut.toList())
            log("[antigravity] .mcp.json servers left out, not approved for this folder or turned off: $names\n")
        }
        return reader.fromConfigMap(
            JsonObject(approved),
            object : McpValueTransform {
                override fun apply(value: String): String = expandVars(value)
            },
        )
    }

    private fun stringSet(obj: JsonObject, key: String): List<String> =
        (obj[key] as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)

    private fun expandVars(text: String): String = ENV_VAR_PATTERN.replace(text) { match ->
        val name = match.groupValues[1]
        val hasDefault = match.groupValues[2].isNotEmpty()
        val defaultVal = match.groupValues[GROUP_DEFAULT_VALUE]
        env(name)?.takeIf(String::isNotEmpty) ?: if (hasDefault) defaultVal else ""
    }

    private fun readJson(path: Path): JsonObject? {
        if (!Files.isRegularFile(path)) return null
        return try {
            JsonScalars.objectOrNull(LENIENT_JSON, Files.readString(path))
        } catch (failure: IOException) {
            HandledFailures.record("antigravity.claude_mcp.read_file", failure)
            log("[antigravity] could not read ${path.fileName}\n")
            null
        }
    }
}

private const val CLAUDE_CONFIG_ENV = "CLAUDE_CONFIG_DIR"

// why: capture group 3 in ENV_VAR_PATTERN holds the fallback value in ${VAR:-default}.
private const val GROUP_DEFAULT_VALUE = 3

private val ENV_VAR_PATTERN = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(:-([^}]*))?\}""")

private val LENIENT_JSON = Json {
    isLenient = true
    ignoreUnknownKeys = true
}
