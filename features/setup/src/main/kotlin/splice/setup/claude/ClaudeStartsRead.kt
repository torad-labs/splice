// NEW: head-catalog (gw-check), split from ClaudeStarts so each file holds one job: how `splice claude check`
// gathers what it reports. `claude` and the old commands come from the daemon, which says how each command
// launches now without launching it (HeadRetirement.launchFacts); an old command counts while splice's link for it
// is in the install's bin folder. The launchers on PATH and the model lists are read from the files: an old
// command's folder (splice's, which retiring removes), the person's own ~/.claude settings, every
// CLAUDE_CONFIG_DIR a launcher names, and the managed settings, which are reported and never edited.
package splice.setup.claude

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.client.ClaudeModelLists
import splice.client.ManagedSettings
import splice.core.config.UserHome
import splice.core.topology.CLAUDE_COMMAND
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.desktop.lane.DOOR_LANE
import splice.launch.install.WrapperBinSource
import splice.launch.install.WrapperLinks
import splice.storage.config.CLAUDE_FOLDER_SETTINGS
import java.nio.file.Path
import java.nio.file.Paths

/** How the checks are gathered from the daemon's [facts] and this machine's files. */
internal class ClaudeStartsRead(
    private val launchers: ClaudeLaunchers,
    bin: Path,
    private val home: Path,
    private val os: String,
) {
    private val links = WrapperLinks(WrapperBinSource { bin }, LogSink {})

    /** The starts and lists, or null when [facts] does not say which old commands there are. */
    fun read(facts: JsonObject): ClaudeStarts? {
        val heads = (facts["heads"] as? JsonArray)?.map { it as? JsonObject ?: return null } ?: return null
        val found = launchers.all()
        val headLists = heads.mapNotNull { JsonScalars.str(it, "folder") }.flatMap { folder ->
            listOf(Paths.get(folder).resolve(CLAUDE_FOLDER_SETTINGS), Paths.get(folder).resolve(STATE_FILE))
                .mapNotNull { lists(it, true) }
        }
        val launcherLists = found.mapNotNull { it.configDir }.flatMap(::folderLists)
        val own = folderLists(home.resolve(UserHome.CLAUDE_DIR))
        val managed = ManagedSettings(os).sources().mapNotNull { lists(it, false) }
        val lists = (headLists + own + launcherLists + managed).distinctBy { it.path.toAbsolutePath().normalize() }
        val listed = lists.map { it.path.parent.toAbsolutePath().normalize() }.toSet()
        return ClaudeStarts(
            listOf(claude(JsonScalars.str(facts, "lane"))) + heads.mapNotNull(::oldCommand) +
                found.map { launcher(it, it.configDir?.toAbsolutePath()?.normalize() in listed) },
            lists,
        )
    }

    private fun claude(lane: String?): ClaudeStart {
        val on = lane == DOOR_LANE
        val why = if (on) null else "on your own Claude login, not the Splice gateway"
        return ClaudeStart(CLAUDE_COMMAND, CLAUDE_KIND, launchers.claude?.toString(), on, on, why)
    }

    /** An old command of an earlier release whose link of splice's is still in the install's bin folder. */
    private fun oldCommand(fact: JsonObject): ClaudeStart? {
        val command = JsonScalars.str(fact, "command") ?: return null
        val link = links.own(command)?.takeIf { command != CLAUDE_COMMAND } ?: return null
        val gateway = JsonScalars.str(fact, "gateway") == "true"
        val why = if (gateway) {
            null
        } else {
            "forwards your own Claude login directly to its provider, not the Splice gateway"
        }
        return ClaudeStart(command, OLD_COMMAND, link.toString(), gateway, gateway, why)
    }

    private fun launcher(found: Launcher, ownList: Boolean): ClaudeStart {
        val why = found.why
            ?: found.configDir?.takeIf { ownList }?.let { "its CLAUDE_CONFIG_DIR $it holds a model list" }
        val name = found.path.fileName.toString()
        return ClaudeStart(name, LAUNCHER_KIND, found.path.toString(), found.gateway, found.gateway && !ownList, why)
    }

    /** The model lists of a Claude folder that is not splice's: its settings and its local settings. Its state is
     *  Claude Code's own, which caches what discovery found. */
    private fun folderLists(folder: Path): List<FoundList> =
        ClaudeModelLists.settingsFiles.mapNotNull { lists(folder.resolve(it), false) }

    private fun lists(file: Path, splice: Boolean): FoundList? {
        val read = ClaudeModelLists.read(file) ?: return null
        val state = file.fileName.toString() == STATE_FILE
        val keys = if (state) ClaudeModelLists.inState(read) else ClaudeModelLists.inSettings(read)
        return FoundList(file, keys, splice).takeIf { keys.isNotEmpty() }
    }
}
