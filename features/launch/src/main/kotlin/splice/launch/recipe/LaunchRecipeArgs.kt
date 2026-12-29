// NEW: Oct 26, 2026 (a relaunch brings a session back as it was) — what the person gave a launch, read back from the
// arguments its client runs with. A relaunch starts a session on the command it was started with, and the launch that
// command makes adds splice's own words again, so only the person's are carried: splice's would arrive twice, and a
// hub file named for the old launch's process is swept once that process is gone.
//
// WHAT A LAUNCH ADDS, in the order LaunchService.launchOutcome writes it after the binary: --dangerously-skip-
// permissions when the launch asked for it (kept, since the session was started with it); the --settings overlay of a
// launch through the wrapped `claude`, or splice's own mark on macOS (LaunchMarker); then the MCP hub's file for the
// launch, or a wrapped launch's own file, as one --mcp-config in splice's state, with a --plugin-dir-no-mcp for each
// plugin the hub runs; on the door each is one word, flag=value (Dec 21). Everything after that is
// the person's, and so is the --effort a launch adds there (Oct 28): a
// relaunch starts at the effort its session started at, and adds none of its own beside it. The servers splice gives
// every launch are splice's too, wherever a build put them: the file of the daemon's own servers (an mcp mode that is
// on) and the peer server, each now the one word `--mcp-config=<value>` in front, the peer's after the binary (Nov 26). So are the words that
// load the mod GPT's scripts run in (ScriptModWords, Dec 22).
package splice.launch.recipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.client.ClaudeArgv
import splice.client.mcp.HUB_PLUGIN_FLAG
import splice.client.mcp.OWN_MCP_FILE_PREFIX
import splice.core.mcp.MCP_CONFIG_FLAG
import splice.core.mcp.PEER_MCP_SERVER
import splice.core.process.LaunchMarker
import splice.core.util.HandledFailures
import java.nio.file.InvalidPathException
import java.nio.file.Path

private const val DANGEROUSLY_SKIP = "--dangerously-skip-permissions"

// why: the key an MCP config names its servers under, read to tell the peer server's inline config
private const val RELAUNCH_SERVERS_KEY = "mcpServers"

/** The words a launch's client was given by the person, after what splice's launch put before them. */
public object LaunchRecipeArgs {
    private val marked = "\"${LaunchMarker.SPLICE_LAUNCH_KEY}\":true"

    /** The person's words among [arguments], the client's arguments after its binary: what follows the launch's own
     *  --settings ([wrapped]: it went through the wrapped `claude`, whose overlay that is) and each --mcp-config file
     *  in splice's [state], with the plugin folders after it, less the servers splice gives every launch wherever a
     *  build of splice put them. A --dangerously-skip-permissions the launch put first stays. */
    public fun callerArgs(arguments: List<String>, state: Path, wrapped: Boolean): List<String> {
        val scriptMod = ScriptModWords(state).words
        // only where Claude Code reads an option: the same word in a prompt or as an option's value is the person's
        val options = ClaudeArgv.placed(arguments).map { it.index }.toSet()
        val launched = arguments.filterIndexed { at, word ->
            at !in options || !(splicesWord(word, state) || word in scriptMod)
        }
        val skip = launched.take(1).filter { it == DANGEROUSLY_SKIP }
        var at = skip.size
        val settings = launched.getOrNull(at + 1)
        val ownSettings = launched.getOrNull(at) == LaunchMarker.SETTINGS_FLAG &&
            settings != null && (wrapped || marked in settings)
        val preservedSettings = if (ownSettings) {
            at += 2
            preservedDoorSettings(settings, state)
        } else {
            emptyList()
        }
        // each of the launch's own: the hub's file with its plugin folders, then the file of splice's own servers
        var own = ownMcpWords(launched, at, state)
        while (own > 0) {
            at = afterPlugins(launched, at + own)
            own = ownMcpWords(launched, at, state)
        }
        return skip + preservedSettings + withoutServers(launched.drop(at), state)
    }

    /** Where the hub's plugin folders at [at] end, each a flag and its value or one word. */
    private fun afterPlugins(launched: List<String>, at: Int): Int {
        var next = at
        while (launched.getOrNull(next) == HUB_PLUGIN_FLAG && next + 1 < launched.size) next += 2
        while (launched.getOrNull(next)?.startsWith("$HUB_PLUGIN_FLAG=") == true) next++
        return next
    }

    /** How many words at [at] name one of the launch's own MCP files in [state]: a flag and its value, the one word a
     *  launch on the door writes, or none. */
    private fun ownMcpWords(launched: List<String>, at: Int, state: Path): Int {
        val word = launched.getOrNull(at) ?: return 0
        return when {
            word == MCP_CONFIG_FLAG && inState(launched.getOrNull(at + 1), state) -> 2
            word.startsWith("$MCP_CONFIG_FLAG=") && inState(word.substringAfter('='), state) -> 1
            else -> 0
        }
    }

    /** When [settings] is a merged door `--settings` file under [state], preserves its caller settings in a fresh
     *  relaunch handoff file so caller hooks, permissions, statusLine, and env survive relaunch. */
    private fun preservedDoorSettings(settings: String, state: Path): List<String> {
        if (!inState(settings, state)) return emptyList()
        val handoff = DoorSettingsFiles(state.resolve(DOOR_SETTINGS_DIR)).handoffForRelaunch(Path.of(settings))
        return handoff?.let { listOf(LaunchMarker.SETTINGS_FLAG, it.toString()) }.orEmpty()
    }

    /** Whether [word] is one of the servers splice gives every launch as the one word `--mcp-config=<value>`, which a
     *  launch puts in front: taking it out strands no other word. */
    private fun splicesWord(word: String, state: Path): Boolean =
        word.startsWith("$MCP_CONFIG_FLAG=") && splices(word.substringAfter('='), state)

    /** [words], the person's, without the servers the build of Nov 25 put after them as a flag and its value: the file
     *  of the daemon's own servers and the peer server's inline config. A flag stays when a word of the person's
     *  follows its value: the flag is then that word's. The launch the relaunch makes names each again in front while
     *  it applies, and none once not. */
    private fun withoutServers(words: List<String>, state: Path): List<String> {
        val dropped = ClaudeArgv.placed(words)
            .filter { it.name == MCP_CONFIG_FLAG && it.attached == null && splices(it.following.firstOrNull(), state) }
            .flatMap { if (it.following.size == 1) listOf(it.index, it.index + 1) else listOf(it.index + 1) }
            .toSet()
        return words.filterIndexed { at, _ -> at !in dropped }
    }

    /** Whether [value], given to `--mcp-config`, is one of the servers splice gives every launch: the daemon's own
     *  servers' file in [state], or the inline config of the peer server alone. Any other is the person's. */
    private fun splices(value: String?, state: Path): Boolean {
        val own = inState(value, state) && Path.of(value.orEmpty()).fileName.toString().startsWith(OWN_MCP_FILE_PREFIX)
        return own || value?.trimStart()?.startsWith("{") == true && peerOnly(value)
    }

    /** Whether [json] is an MCP config whose one server is splice's peer server. */
    private fun peerOnly(json: String): Boolean = try {
        val servers = Json.parseToJsonElement(json).jsonObject[RELAUNCH_SERVERS_KEY] as? JsonObject
        servers?.keys == setOf(PEER_MCP_SERVER)
    } catch (failure: IllegalArgumentException) {
        // not JSON, or not an object: kotlinx's SerializationException is one
        HandledFailures.record("launch_recipe_args.parse_peer_mcp", failure)
        false
    }

    /** Whether [value] is a file in splice's [state], where a launch writes its MCP files; any other is the person's. */
    private fun inState(value: String?, state: Path): Boolean = try {
        val under = state.toAbsolutePath().normalize()
        value != null && Path.of(value).let { it.isAbsolute && it.normalize().startsWith(under) }
    } catch (failure: InvalidPathException) {
        HandledFailures.record("launch_recipe_args.parse_state_path", failure)
        false
    }
}
