// NEW: Claude Desktop's side of what CapabilityLook reads: the program, the mode splice has it in (its record, in the
// state folder splice.toml names, against Desktop's library), the side-by-side launchers, and what Claude Code's
// managed settings say for its Code tab (WrapperSettings). Split from CapabilityLook.kt (Nov 23, 2026,
// concentration). It only reads.
package splice.setup.capability

import splice.client.ManagedSettings
import splice.client.desktop.DesktopAppConfig
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopCodeLaunch
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.SideBySideLaunchers
import splice.launch.install.InstallCommand
import splice.setup.DaemonUp
import splice.setup.beside.SideBySideDesktop
import splice.topology.TopologyStatePaths

/** [managed] is Claude Code's managed settings on this OS; null reads none. */
public class DesktopFactsRead(
    private val env: EnvReader,
    private val osName: String,
    private val managed: ManagedSettings? = ManagedSettings(osName),
) {
    private val quiet = TerminalOutput { }

    public fun read(topology: Topology?): DesktopFacts {
        val program = Cancellables.runCatchingBestEffort {
            SideBySideDesktop(env, quiet, quiet, DaemonUp { false }, osName = osName).findClaudeDesktop()
        }.onFailure { HandledFailures.record("capability.desktop.find_program", it) }.getOrNull()
        val cli = Cancellables.runCatchingBestEffort {
            InstallCommand(quiet, quiet).runsShim(CLAUDE_SPLICE_COMMAND, env)
        }.onFailure { HandledFailures.record("capability.desktop.runs_shim", it) }.getOrDefault(false)
        val app = SideBySideLaunchers(env, osName).isInstalled()
        val state = TopologyStatePaths(env).of(topology).stateDir
        val native = managed?.let { DesktopCodeLaunch(env, state, it).native() } == true
        val settings = Cancellables.runCatchingBestEffort {
            managed?.reading(env)?.let { WrapperSettings(it, DesktopPrograms(state).launch) }
        }.onFailure { HandledFailures.record("capability.desktop.managed_settings", it) }.getOrNull()
        val (mode, managedDesktop) = mode(topology)
        return DesktopFacts(program, mode, cli, app, settings, managedDesktop, native)
    }

    /** Desktop's mode as `splice doctor` reads it (DesktopLook): splice's record, in [topology]'s state folder, against
     *  Desktop's library; and whether a managed Desktop configuration exists. */
    private fun mode(topology: Topology?): Pair<DesktopMode, Boolean> = Cancellables.runCatchingBestEffort {
        val paths = TopologyStatePaths(env).of(topology)
        val library = DesktopAppLibrary(DesktopAppConfig(env, osName))
        val mode = DesktopAppMode(
            DesktopRecords(paths.desktopFile, LogSink { }),
            library,
            DesktopPrograms(paths.stateDir),
        ).mode()
        mode to library.managed()
    }.onFailure { HandledFailures.record("capability.desktop.mode", it) }.getOrDefault(DesktopMode.OFF to false)
}
