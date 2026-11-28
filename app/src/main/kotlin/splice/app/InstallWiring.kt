// NEW: compose `splice install` / `uninstall` / `init` with the terminal (LAYOUT-01). The install
// verbs moved to features/launch and write through TerminalOutput; `init` writes the starter
// topology, which is app's wiring, so it stays here.
package splice.app

import splice.app.cli.AdminSupport
import splice.app.desktop.setup.DesktopRetire
import splice.app.desktop.setup.SideBySideLaunchers
import splice.app.manager.ManagerHome
import splice.client.login.DoorLogin
import splice.core.config.InstallPaths
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.launch.install.InstallCommand
import splice.lifecycle.hub.HubUnits
import splice.lifecycle.units.DAEMON_UNIT_NAME
import splice.lifecycle.units.DaemonUnit
import splice.lifecycle.units.ListenerSockets
import splice.lifecycle.units.SpliceUnits
import splice.lifecycle.units.UninstallUnits
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.Path

internal object InstallWiring {
    /** The install verbs against the operator's terminal: stdout for progress, stderr for refusals. */
    fun command(): InstallCommand = InstallCommand(TerminalOutput(::println), TerminalOutput(System.err::println))

    /** After `splice install --all` on Linux: splice's own systemd user units, laid where systemd looks for a user's
     *  installed units (SpliceUnits). The daemon's runs the `splice` link this install made on the JDK it ran on, and
     *  the MCP hub's are laid when its front is installed beside the jar. */
    fun layUnits(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
        if (!linux()) return
        val output = TerminalOutput(::println)
        val folder = unitFolder(env, output)
        val hub = if (frontInstalled(env)) HubUnits(folder, output).templates() else emptyMap()
        val daemon = DaemonUnit(
            Path.of(System.getProperty("java.home")),
            InstallPaths(envReader = env).binDir.resolve("splice"),
        )
        val unit = daemon.bytes()
        if (unit == null) daemon.refusal()?.let(output::line)
        folder.lay(if (unit == null) hub else hub + (DAEMON_UNIT_NAME to unit))
    }

    /** After `splice uninstall --all` on Linux: the units splice laid are stopped, disabled and removed (UninstallUnits),
     *  so neither the daemon nor the MCP hub starts again from the jar left on disk, and no socket holds splice's ports.
     *  Uninstalling one head's command leaves them, since splice.toml still names that head. */
    fun retireUnits(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
        if (!linux()) return
        val output = TerminalOutput(::println)
        UninstallUnits(unitFolder(env, output), output).retire()
    }

    /** After `splice uninstall --all`: splice's /login taken out of the person's Claude folder, and only splice's
     *  (docs/specs/door-default.md, decision 5). A /login they wrote stays. */
    fun retireLogin(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
        val login = DoorLogin(UserHome.claudeDir(env), StatePaths(envReader = env).doorLoginDir)
        val output = TerminalOutput(::println)
        Cancellables.runCatchingCancellable { login.remove() }.fold(
            onSuccess = { if (it) output.line("splice: removed splice's /login from ${UserHome.claudeDir(env)}") },
            onFailure = { output.line("splice: failed to remove splice's /login: ${SafeFailureText.render(it)}") },
        )
    }

    /** After `splice uninstall --all`: Claude Desktop put back as it was before `splice desktop on` (DesktopRetire),
     *  and only what splice changed there. The daemon is stopped by then, so this needs none. */
    fun retireDesktop(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
        val out = TerminalOutput(::println)
        DesktopRetire(env, out).retire()
        val launchers = SideBySideLaunchers(env)
        Cancellables.runCatchingCancellable { launchers.removeIfManaged() }.onSuccess { removed ->
            if (removed) out.line("splice: removed Claude (Splice) app launcher (${launchers.desktopLauncherPath()})")
        }
    }

    /** The daemon's listening sockets as systemd units, which `splice restart` lays and starts so systemd holds
     *  splice's ports across a restart; null off Linux, where there is no systemd to hold them. */
    fun listenerSockets(env: EnvReader): ListenerSockets? {
        if (!linux()) return null
        val output = TerminalOutput(::println)
        return ListenerSockets(unitFolder(env, output), output)
    }

    /** An upgrade's aftercare, on Linux with the hub's front installed: the hub's units laid again where splice's own
     *  differ from this release's, and `mcp-front.env` written again, as `splice install --all` and `splice init` lay
     *  them. Nothing is enabled, started or restarted. Answers a line per thing that changed. */
    fun refreshHub(env: EnvReader): List<String> {
        if (!linux() || !frontInstalled(env)) return emptyList()
        val said = mutableListOf<String>()
        val output = TerminalOutput { said += it.removePrefix("splice: ") }
        val folder = unitFolder(env, output)
        folder.lay(HubUnits(folder, output).templates())
        // Read, never made: an upgrade writes no splice.toml, so a missing or broken one reads as none.
        val path = TopologyLoader.configPath(env)
        val topology = Cancellables.runCatchingBestEffort {
            if (Files.isRegularFile(path)) TopologyLoader.parse(Files.readString(path)) else null
        }.getOrNull()
        McpFrontEnv(path.resolveSibling("mcp-front.env"))
            .write(StatePaths(envReader = env).stateDir.resolve("mcp-hub"), AdminSupport.controlPort(topology, env))
            ?.let { said += it.removePrefix("splice: ") }
        return said
    }

    /** The MCP hub's units, on Linux with the hub's front installed beside the jar; null anywhere else. */
    fun units(env: EnvReader): HubUnits? {
        if (!linux() || !frontInstalled(env)) return null
        val output = TerminalOutput(::println)
        return HubUnits(unitFolder(env, output), output)
    }

    /** Splice's own systemd user units folder on Linux, for `splice upgrade` to refresh `splice.service`; null off
     *  Linux (#525). */
    fun daemonUnits(env: EnvReader): SpliceUnits? =
        if (linux()) unitFolder(env, TerminalOutput(::println)) else null

    /** Splice's units folder under the user's data home, beneath the user's own folder under the config home, whose
     *  units override splice's. The record of the copies splice once wrote into the latter lives in splice's state,
     *  under mcp-hub. */
    private fun unitFolder(env: EnvReader, output: TerminalOutput): SpliceUnits {
        val home = UserHome.dir(env)
        val data = env("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".local").resolve("share")
        val config = env("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: home.resolve(".config")
        val record = StatePaths(envReader = env).stateDir.resolve("mcp-hub").resolve("units-written")
        val user = Path.of("systemd", "user")
        return SpliceUnits(data.resolve(user), config.resolve(user), record, output)
    }

    private fun linux(): Boolean = System.getProperty("os.name").startsWith("Linux")

    private fun frontInstalled(env: EnvReader): Boolean =
        Files.exists(InstallPaths(envReader = env).shareDir.resolve("splice-mcp-front"))

    /** `splice init`: the starter topology the install verbs read, written only when absent; the splice manager's folder
     *  beside it (ManagerHome), which install.sh installs by running init on every install; and on Linux the MCP hub
     *  front's environment file, which its unit reads (the hub runs under systemd --user, so nowhere else). Its lines
     *  leave through [output], which setup holds until its spinner has stopped. */
    fun init(env: EnvReader, output: TerminalOutput = TerminalOutput(::println)) {
        val path = TopologyLoader.configPath(env)
        val existed = Files.exists(path)
        val topology = TopologyLoader.loadOrMaterialize(path)
        output.line(if (existed) "splice: topology already at $path" else "splice: wrote starter topology to $path")
        // The daemon's own state resolver, so init and boot keep one record of what splice wrote there.
        val stateDir = TopologyStatePaths(env).of(topology).stateDir
        ManagerHome(path, stateDir, LogSink { print(it) }).ensureBestEffort()
            ?.let { output.line("splice: the splice manager's folder is $it") }
        if (linux()) {
            val hubDir = StatePaths(envReader = env).stateDir.resolve("mcp-hub")
            McpFrontEnv(path.resolveSibling("mcp-front.env"))
                .write(hubDir, AdminSupport.controlPort(topology, env))
                ?.let(output::line)
        }
    }
}

// The target `splice install` and `uninstall` take for the whole of splice, not one head's command.
internal const val ALL_OF_SPLICE = "--all"
