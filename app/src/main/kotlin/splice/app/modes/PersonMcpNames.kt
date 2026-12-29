// NEW: modes-mcp name clash (Nov 25, 2026). The names of the person's own MCP servers, for the mcp modes to yield a
// name the person already uses, from every place they can declare one that splice reads or writes: what the daemon's
// MCP host reads (McpGlobalRead: what they imported into splice, `~/.claude.json`'s and registered services), the usual
// Desktop's `claude_desktop_config.json` (whose servers splice copies into a gateway profile), and each gateway
// profile's own (`Claude-3p`, McpDesktopSync), where every entry but splice's own bridge entry is theirs. The modes ask
// at every request to their address, so the servers are read again only when one of those files has changed since the
// last reading: a stat a file, and a listing of Desktop's config folder for the profiles beside it.
package splice.app.modes

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.McpServiceRegistry
import splice.core.mcp.CLAUDE_JSON_FILE
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.desktop.mcp.McpDesktopSync
import splice.desktop.setup.DesktopMcpEntries
import splice.desktop.setup.DesktopProfileSync
import splice.desktop.setup.DesktopPrograms
import splice.mcp.harness.McpGlobalRead
import splice.modeshost.McpNames
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** The person's own MCP server names for [home], [paths] and the environment [env] names Desktop's folders by, read
 *  again only when their files change. */
internal class PersonMcpNames(
    home: Path,
    paths: StatePaths,
    env: EnvReader = paths.envReader,
    osName: String = System.getProperty("os.name").orEmpty(),
) : McpNames {
    private val services = McpServiceRegistry(home, env, paths)
    private val registry = McpUserRegistry(paths)
    private val read = McpGlobalRead(home, LogSink {}, services, registry)
    private val files = listOf(home.resolve(CLAUDE_JSON_FILE), registry.file)
    private val desktop = DesktopProfileSync(env, osName, home)
    private val usualDesktop = desktop.sourceAppDataPath()
    private val gateways = McpDesktopSync(home, paths, env, osName)
    private val bridge = DesktopMcpEntries(DesktopPrograms(paths.stateDir).mcp.toString())

    @Volatile
    private var last: Reading? = null

    override fun names(): Set<String> {
        val profiles = gatewayProfiles()
        val watched = files + services.files() + (listOf(usualDesktop) + profiles).map(desktop::configIn)
        val stamps = watched.associateWith(::stamp)
        last?.takeIf { it.stamps == stamps }?.let { return it.names }
        val usual = servers(usualDesktop)
        val inProfiles = profiles.map(::servers)
        val theirs = inProfiles.filterNotNull().flatMap { held ->
            held.filter { (name, entry) -> !bridge.ours(name, entry) }.keys
        }
        val names = (read.inputs().map { it.name } + usual?.keys.orEmpty() + theirs).toSet()
        // One that could not be read is read again next time: it may be readable then with no file changed.
        if (usual != null && null !in inProfiles) last = Reading(stamps, names)
        return names
    }

    /** Each gateway profile; none when Desktop's config folder can't be listed, which fails no request or launch. */
    private fun gatewayProfiles(): List<Path> = try {
        gateways.profiles()
    } catch (failure: IOException) {
        HandledFailures.record("modes.person_mcp.profiles_io", failure)
        emptyList()
    } catch (failure: UncheckedIOException) {
        HandledFailures.record("modes.person_mcp.profiles_unchecked_io", failure)
        emptyList()
    }

    /** The servers of the Desktop profile [appData], or null when it can't be read. */
    private fun servers(appData: Path): JsonObject? = try {
        desktop.serversIn(appData)
    } catch (failure: IOException) {
        HandledFailures.record("modes.person_mcp.servers_io", failure)
        null
    } catch (failure: UncheckedIOException) {
        HandledFailures.record("modes.person_mcp.servers_unchecked_io", failure)
        null
    }

    /** [path]'s modification time and size, through a link as the read follows one (a configuration a dotfile manager
     *  keeps as a link changes in its target), or null when it is no file or can't be asked. */
    private fun stamp(path: Path): Pair<FileTime, Long>? = try {
        if (Files.isRegularFile(path)) {
            Files.getLastModifiedTime(path) to Files.size(path)
        } else {
            null
        }
    } catch (failure: IOException) {
        HandledFailures.record("modes.person_mcp.stamp_io", failure)
        null
    }

    private data class Reading(val stamps: Map<Path, Pair<FileTime, Long>?>, val names: Set<String>)
}
