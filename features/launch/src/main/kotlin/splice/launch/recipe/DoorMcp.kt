// NEW: Dec 21, 2026 — the MCP servers splice names on a launch of Claude Code on the door: the ones the MCP hub runs for
// every session of this machine, and the ones the daemon answers itself. Until this, only a head's launch asked the hub,
// so a machine whose `claude` is on the door, or whose sessions are Claude Desktop's, ran one copy of every server for
// each session and none in the hub.
package splice.launch.recipe

import splice.client.ClaudeArgv
import splice.client.mcp.HubLaunchArgs
import splice.client.mcp.HubLaunchFor
import splice.client.wrap.WrappedHead
import splice.storage.io.PathProbe
import java.nio.file.Path

internal class DoorMcp(private val wrap: WrappedHead, private val plugins: LaunchPlugins) {
    /** Claude Code's switches that leave out the servers of the person's own config. The hub stands in for those, so a
     *  launch that asks for none of them gets none from the hub either. */
    private val withoutOwnServers = listOf("--strict-mcp-config", "--bare", "--safe-mode")

    /** What [door]'s launch of [claude] says of its servers in front of [asked], the person's words. [cleared] are the
     *  variables the launch takes out of [caller]'s environment. */
    fun servers(
        door: DoorLaunchSpec,
        caller: LaunchCaller,
        cleared: List<String>,
        claude: String,
        asked: List<String>,
    ): HubLaunchArgs {
        val root = door.env[CONFIG_DIR] ?: caller.inheritedConfigDir?.takeUnless { CONFIG_DIR in cleared }
        val hub = if (ownServersLeftOut(asked)) HubLaunchArgs(emptyList()) else hosted(root, caller, claude)
        // The door runs no head, so a mode's every-head value decides.
        val own = plugins.ownMcp?.added(emptyList(), "", OWN_MCP_CALLER_DOOR, asked).orEmpty()
        return hub.copy(args = hub.args + own)
    }

    /** The hub's servers for a launch of [claude] over the config home [root], the person's own when null. Each flag is
     *  one word with its value: `--mcp-config` takes several, and would take the word after it for one. */
    fun hosted(root: String?, caller: LaunchCaller, claude: String): HubLaunchArgs {
        val own = wrap.ownHome().configDir
        val home = if (root.isNullOrEmpty()) own else PathProbe.spelled(root)?.takeIf(Path::isAbsolute)?.normalize()
        // Claude Code reads a relative root from its own folder, and no plan made here would name the same one.
        if (home == null) return HubLaunchArgs(emptyList())
        val launch = HubLaunchFor(
            configDir = home,
            folder = caller.absoluteCwd(),
            launch = caller.launch,
            claude = PathProbe.spelled(claude),
            // only the person's own home may fall back to the servers its .claude.json names
            overlayHead = "".takeIf { home == own },
        )
        val carried = plugins.hubLaunch?.args(launch) ?: return HubLaunchArgs(emptyList())
        return carried.copy(args = carried.args.chunked(2) { (flag, value) -> "$flag=$value" })
    }

    private fun ownServersLeftOut(asked: List<String>): Boolean {
        if (ClaudeArgv.options(asked).names.any(withoutOwnServers::contains)) return true
        val at = asked.indexOfLast { it == SETTING_SOURCES || it.startsWith("$SETTING_SOURCES=") }
        if (at < 0) return false
        val word = asked[at]
        val sources = if (word == SETTING_SOURCES) asked.getOrNull(at + 1).orEmpty() else word.substringAfter('=')
        return "user" !in sources.split(',').map(String::trim)
    }
}

// why: the variable that moves Claude Code's whole config root, and the servers it reads with it.
private const val CONFIG_DIR = "CLAUDE_CONFIG_DIR"

// why: Claude Code's switch naming whose settings a session reads; without `user`, none of the person's own.
private const val SETTING_SOURCES = "--setting-sources"
