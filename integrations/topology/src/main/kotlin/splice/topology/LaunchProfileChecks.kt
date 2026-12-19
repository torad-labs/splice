package splice.topology

import splice.core.config.UserHome
import splice.core.topology.KEEP_HOOKS_ALL
import splice.core.topology.KEEP_HOOKS_NONE
import splice.core.topology.KEEP_HOOKS_OWN
import splice.core.topology.LaunchProfileConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.profile.PROFILE_STATE_PATH_RULE
import splice.storage.config.HeadConfigDirs
import splice.storage.config.ProfileStatePaths
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import java.nio.file.Path

/** Why a `[launch.profiles.<name>]` table cannot run, each finding at its dotted path, so boot refuses them all at
 *  once. */
internal class LaunchProfileChecks(
    private val topology: Topology,
    private val home: Path = UserHome.dir(),
    /** Where a profile with no `dir` lives: the root the launch builds it under, in the state `[daemon] state_dir`
     *  names when it names one. */
    private val defaultRoot: Path = (
        topology.daemon.stateDir?.takeIf(String::isNotBlank)?.let { UserHome.declared(it, home) }
            ?.let { StatePaths(baseOverride = it) } ?: StatePaths(homeDir = home)
        ).launchProfilesDir,
) {

    fun findings(): List<TopologyFinding> {
        val profiles = topology.launch.profiles
        val each = profiles.flatMap { (name, profile) ->
            listOfNotNull(name(name), dir(name, profile), keepHooks(name, profile)) + entries(name, profile)
        }
        return each + sourceFindings(profiles) + shared(profiles)
    }

    private fun name(name: String): TopologyFinding? =
        TopologyFinding("launch.profiles.$name", PROFILE_NAME_RULE).takeUnless { profileName.matches(name) }

    /** A `dir` that is relative, or is, holds or sits inside a folder no profile may be in. */
    private fun dir(name: String, profile: LaunchProfileConfig): TopologyFinding? {
        val raw = profile.dir?.takeIf(String::isNotBlank)
        val folder = profile.folder(name, home, defaultRoot)
        val why = if (raw != null && !folder.isAbsolute) {
            RELATIVE_RULE
        } else {
            profile.refusal(
                folder,
                home,
            ) { PathProbe.real(it) }
        }
        return why?.let { TopologyFinding("launch.profiles.$name.dir", "$it; name a folder of the profile's own") }
    }

    private fun sourceFindings(profiles: Map<String, LaunchProfileConfig>): List<TopologyFinding> {
        val named = profiles.filterValues { it.claudeJson != null }
        if (named.isEmpty()) return emptyList()
        val headDirs = topology.heads.map { (key, head) -> HeadConfigDirs.of(key, head.claude.configDir, home) }
        return named.mapNotNull { (name, profile) ->
            val folder = PathProbe.real(profile.folder(name, home, defaultRoot))
            val paths = ProfileStatePaths(home, defaultRoot, headDirs, folder)
            TopologyFinding("launch.profiles.$name.claude_json", "$PROFILE_STATE_PATH_RULE; $SOURCE_HINT")
                .takeIf { paths.named(requireNotNull(profile.claudeJson)) == null }
        }
    }

    private fun keepHooks(name: String, profile: LaunchProfileConfig): TopologyFinding? =
        TopologyFinding(
            "launch.profiles.$name.keep_hooks",
            "must be \"$KEEP_HOOKS_OWN\" (your settings files' hooks, no plugin's), \"$KEEP_HOOKS_ALL\" (those and " +
                "the kept plugins' hooks) or \"$KEEP_HOOKS_NONE\"",
        ).takeUnless { profile.keepHooks in keepHooksWords }

    /** A blank list entry, a multiline or angle-bracketed block marker, or a name prefix with a `/`. */
    private fun entries(name: String, profile: LaunchProfileConfig): List<TopologyFinding> {
        val lists = mapOf(
            "drop_hooks" to profile.dropHooks,
            "keep_plugins" to profile.keepPlugins,
            "drop_blocks" to profile.dropBlocks,
            "drop_names" to profile.dropNames,
        )
        val blank = lists.filterValues { list -> list.any(String::isBlank) }.keys
            .map { TopologyFinding("launch.profiles.$name.$it", "has a blank entry; remove it") }
        val marker = profile.dropBlocks.filter { marker -> marker.any { it in "\n<>" } }
            .map { TopologyFinding("launch.profiles.$name.drop_blocks", MARKER_RULE) }.distinct()
        val prefix = profile.dropNames.filter { it.contains('/') }
            .map { TopologyFinding("launch.profiles.$name.drop_names", PREFIX_RULE) }.distinct()
        return blank + marker + prefix
    }

    /** Two profiles over one folder would rebuild each other's. One folder is one folder however it is reached, a
     *  link included. */
    private fun shared(profiles: Map<String, LaunchProfileConfig>): List<TopologyFinding> =
        profiles.entries.groupBy { (name, profile) -> PathProbe.real(profile.folder(name, home, defaultRoot)) }
            .values.filter { it.size > 1 }
            .flatMap { same -> same.map { it.key } }
            .map { TopologyFinding("launch.profiles.$it.dir", "is another profile's folder too; give each its own") }
}

private val keepHooksWords = setOf(KEEP_HOOKS_OWN, KEEP_HOOKS_ALL, KEEP_HOOKS_NONE)

// A profile's name is a folder's name when it has no `dir`, and a word on the command line.
private val profileName = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

private const val PROFILE_NAME_RULE =
    "must be a letter or digit, then up to 63 letters, digits, - or _, since it names a folder and a launch's --profile"

private const val MARKER_RULE = "each marker must fit on one line and hold no < or >"

private const val PREFIX_RULE = "each prefix is the start of a name, so it holds no /"

private const val RELATIVE_RULE = "must be an absolute folder or start with ~/"

private const val SOURCE_HINT = "name the .claude.json your MCP servers and projects are read from, or remove it"
