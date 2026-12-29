// NEW: door-default (docs/specs/door-default.md, decision 2). The recipe of a launch of `claude` on the door, from what
// the door says it carries. Claude Code runs over the person's own Claude folder, so nothing is materialized and no
// head's resume applies: the person's own arguments follow splice's as they are. Split from LaunchService, whose
// wrap and binary it reads. #791 (Nov 23, 2026): it plants what a head's launch plants from the same helpers (the
// client's timers and wall header from the heads' walls, the windows from the door's, NO_PROXY with the door's host),
// and says every value that is no secret again in the overlay's `env`, which a person's settings files cannot outrank.
// modes-mcp (Nov 25, 2026): the servers the daemon answers itself are no head's, so they are named here as on a head's
// launch: before, only a head's launch named them, and `claude` on the door never had an mcp mode's tools. Their file
// goes in front of the person's words as one word (OwnMcpLaunch), so each of those keeps the meaning it had.
// Dec 21, 2026: so do the servers the MCP hub runs. Only a head's launch asked the hub, so once `claude` moved to the
// door every session started a copy of each of its MCP servers, and the hub ran none (DoorMcp).
package splice.launch.recipe

import splice.client.ClaudeArgv
import splice.client.ClaudeOptions
import splice.client.GlobalSettings
import splice.client.desktop.DoorOverlayMerge
import splice.client.desktop.GATEWAY_BASE_URL
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.core.client.LAUNCH_PROVIDER_HEADER
import splice.core.client.NO_HOLD_HEADER
import splice.core.config.UserHome
import splice.core.process.LaunchMarker
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.launch.LaunchOutcome
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink

internal class DoorRecipe(
    private val wrap: WrappedHead,
    /** Read per launch, as LaunchService reads it: the real binary behind a wrapped `claude`. */
    private val wrapState: WrapStateRead,
    private val claudeBinary: String,
    envReader: EnvReader,
    settingsDir: Path = StatePaths(
        envReader = envReader,
        homeDir = wrap.ownHome().configDir.parent ?: UserHome.dir(envReader),
    ).stateDir.resolve(DOOR_SETTINGS_DIR),
    /** The launch notices, the servers the MCP hub runs and the ones the daemon answers itself (the mcp modes that are
     *  on), each asked at every launch, so a mode switched on reaches the next one. */
    private val plugins: LaunchPlugins = LaunchPlugins(),
) {
    private val ambient = LaunchAmbient(envReader)
    private val mcp = DoorMcp(wrap, plugins)
    private val settingsFiles = DoorSettingsFiles(settingsDir)
    private val cliPlugin = wrap.ownHome().configDir.resolve("splice-terminal-plugin")
    private val isolatedOptions = setOf("--bare", "--setting-sources", "--print", "-p", "--safe-mode", "--desktop")

    /** The launch [door] carries, with the person's [extraArgs]. An inherited CLAUDE_CONFIG_DIR that is one of
     *  [headDirs] (a session started inside a head's) is taken out, and a root of the person's own is kept; [door]'s
     *  notice, what that head's own launch would say (head-catalog), is on a line of its own. */
    fun outcome(
        door: DoorLaunchSpec,
        extraArgs: List<String>,
        dangerouslySkipPermissions: Boolean,
        caller: LaunchCaller,
        headDirs: List<Path>,
    ): LaunchOutcome {
        val program = when (val chosen = caller.ambient.choices.choose(wrapState, claudeBinary)) {
            is Program.Failed -> return chosen.refusal
            is Program.Ready -> chosen
        }
        val noHold = caller.ambient.noHold == true
        val options = ClaudeArgv.options(extraArgs)
        val held = held(door, options.namesModel, caller.ambient)
        val config = wrap.ownHome().configRootUnsets(caller.inheritedConfigDir, headDirs)
        val plugin = terminalPlugin(caller, config, door, options)
        return when (val merged = DoorOverlayMerge(door.overlay, caller.cwd, held).merge(extraArgs)) {
            is DoorOverlayMerge.Merged.Refused -> LaunchOutcome.Refused(merged.reason)
            is DoorOverlayMerge.Merged.Ready -> try {
                val settingsArg = settingsArg(merged, caller.launch)
                val claude = program.file
                val servers = mcp.servers(door, caller, config, claude, merged.args)
                val own = LaunchMarker.settingsArgs(settingsArg) + servers.args
                val argv = arguments(claude, dangerouslySkipPermissions, own, plugin, merged.args)
                val wallMs = door.wallMs?.let { LaunchClientTimers.wallMs(it, noHold) }
                val ownHeaders = listOfNotNull(
                    "$NO_HOLD_HEADER: 1".takeIf { noHold },
                    door.provider?.let { "$LAUNCH_PROVIDER_HEADER: $it" },
                )
                val headers = ambient.customHeaders(
                    wallMs,
                    ownHeaders,
                    merged.headers,
                    stripNoHold = caller.ambient.noHold != null,
                )
                // what the overlay says empty, the process environment takes out
                val cleared = held.filterValues(String::isEmpty).keys
                val env = door.env - cleared + held.filterValues(String::isNotEmpty) + headers
                val unset = door.unset + config + cleared
                val settings = GlobalSettings(wrap.ownHome().configDir.parent).problem()
                val notices = listOf(servers.warning, door.notice, program.notice, settings)
                val warning = launchWarning(notices, dangerouslySkipPermissions)
                val launch = LaunchEnvironment(env, (unset - env.keys).distinct())
                LaunchOutcome.Ready(launch.recipe(argv, warning, caller, plugins.launchNotices))
            } catch (e: IOException) {
                LaunchOutcome.Refused(
                    "could not write merged ${LaunchMarker.SETTINGS_FLAG} file: ${SafeFailureText.render(e)}",
                )
            }
        }
    }

    private fun launchWarning(notices: List<String?>, skip: Boolean): String? {
        val danger = "dangerouslySkipPermissions engaged: $DANGER".takeIf { skip }
        return (listOf(danger) + notices).filterNotNull().takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun terminalPlugin(
        caller: LaunchCaller,
        unset: List<String>,
        door: DoorLaunchSpec,
        options: ClaudeOptions,
    ): String? {
        // Only a terminal launch names a command. Headless workers may append their print flags later.
        if (caller.command == null || options.names.any(isolatedOptions::contains)) return null
        val inherited = caller.inheritedConfigDir?.takeUnless { "CLAUDE_CONFIG_DIR" in unset }
        val ownRoot = inherited.isNullOrEmpty() || PathProbe.spelled(inherited)?.normalize() == cliPlugin.parent
        val eligible = ownRoot && "CLAUDE_CONFIG_DIR" !in door.env
        if (!eligible || !cliPlugin.isSymbolicLink()) return null
        return PathProbe.resolved(cliPlugin)?.toString()?.takeUnless { path ->
            path in options.pluginDirs || cliPlugin.toString() in options.pluginDirs
        }
    }

    private fun arguments(
        claude: String,
        skip: Boolean,
        own: List<String>,
        plugin: String?,
        args: List<String>,
    ): List<String> = buildList {
        add(claude)
        if (skip) add("--dangerously-skip-permissions")
        addAll(own)
        // A terminal's dialog integrations must not register permission hooks in Desktop.
        if (plugin != null) add("--plugin-dir=$plugin")
        addAll(args)
    }

    private fun settingsArg(merged: DoorOverlayMerge.Merged.Ready, launchId: String?): String =
        merged.callerSettings?.let { settingsFiles.write(launchId, merged.overlay, it).toString() } ?: merged.overlay

    /** What [door]'s launch plants beside what it carries, each in the process environment and in the overlay's `env`:
     *  the client's timers for the longest wall of its providers and heads, the door's window as the context and
     *  compaction windows, and NO_PROXY with [callerAmbient]'s entries and the door's host; and with [modelGiven], the
     *  person's `--model`, an empty starting model, which the process environment takes out. None is a secret. */
    private fun held(
        door: DoorLaunchSpec,
        modelGiven: Boolean,
        callerAmbient: LaunchCallerAmbient,
    ): Map<String, String> = buildMap {
        door.wallMs?.let { putAll(LaunchClientTimers.of(it, callerAmbient.noHold == true)) }
        putAll(LaunchModelEnvironment.gatewayWindows(door.window))
        putAll(ambient.noProxy(door.env[GATEWAY_BASE_URL], callerAmbient.noProxy))
        if (modelGiven) put(STARTING_MODEL, "")
    }
}

/** Claude Code's variable for the model a session starts on, which its `--model` outranks. */
private const val STARTING_MODEL = "ANTHROPIC_MODEL"

/** What a launch with `--dangerously-skip-permissions` is told, after where it runs. */
internal const val DANGER = "Claude Code runs with --dangerously-skip-permissions (no permission prompts)."
