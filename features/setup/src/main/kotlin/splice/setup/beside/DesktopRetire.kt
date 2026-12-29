// NEW: desktop-full (docs/specs/desktop-full.md, df-uninstall). `splice uninstall` of the whole of splice puts Claude
// Desktop back, beside the units and the /login it takes away (InstallWiring). It takes splice's configuration out of
// Desktop's library exactly as `splice desktop off` does (DesktopAppMode.takeOut), with no daemon, since uninstall
// stops it, removes the credential helper, and leaves the record saying off. A door an older splice opened through
// Desktop's environment store, which splice can't write, is named with the variables to remove there. Off, it says
// nothing. A library splice can't read or write is named in one line and uninstall goes on: nothing that isn't splice's
// is ever deleted.
package splice.setup.beside

import splice.client.desktop.DESKTOP_ENV_PLACE
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.DesktopEnvironment
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopPrograms
import splice.sessions.command.hook.StreamDevice
import splice.sessions.command.hook.StreamTerminal
import splice.setup.capability.AFTER_CHANGE
import splice.setup.desktop.ManagedSettingsInstaller
import splice.setup.desktop.ManagedUninstallResult
import splice.setup.desktop.SudoRunner
import splice.topology.TopologyStatePaths

public class DesktopRetire(
    env: EnvReader,
    private val output: TerminalOutput,
    private val managedInstaller: ManagedSettingsInstaller = ManagedSettingsInstaller(env, SudoRunner(output)),
    private val stdin: StreamTerminal = StreamDevice(),
) {
    private val paths = TopologyStatePaths(env).current()
    private val config = DesktopAppConfig(env)
    private val records = DesktopRecords(paths.desktopFile, LogSink { output.line(it.trimEnd()) })
    private val programs = DesktopPrograms(paths.stateDir, env)
    private val app = DesktopAppMode(records, DesktopAppLibrary(config), programs)

    public fun retire() {
        val record = records.get()
        when {
            record.appLibrary != null -> takeOut(TOOK_OUT, "left Claude Desktop's configuration as it is")
            record.on && !app.hasBeside() -> {
                output.line("$STILL_SET $DESKTOP_ENV_PLACE:")
                DesktopEnvironment().names.forEach { output.line("  $it") }
            }
            record.on -> takeOut(null, "could not take all of Claude (Splice) out")
        }
        retireManagedSettings()
    }

    /** Reverts Splice's managed settings wrapper if present; never fails uninstall. */
    private fun retireManagedSettings() {
        Cancellables.runCatchingCancellable {
            managedInstaller.uninstall(programs.launch, allowSudo = stdin.isTerminal())
        }.fold(
            onSuccess = ::reportManagedRevert,
            onFailure = {
                output.line(
                    "splice: could not check managed settings during uninstall: ${SafeFailureText.render(it)}; " +
                        "run `splice desktop wrapper --uninstall` to revert manually",
                )
            },
        )
    }

    private fun reportManagedRevert(result: ManagedUninstallResult) {
        when (result) {
            ManagedUninstallResult.NotInstalled -> Unit
            is ManagedUninstallResult.Uninstalled -> reportUninstalled(result)
            is ManagedUninstallResult.ManualRequired -> reportRevertCommands(
                "splice: managed settings at ${result.file} still name Splice's wrapper (${result.reason}).",
                result.commands,
            )
            is ManagedUninstallResult.Failed -> reportRevertCommands(
                "splice: could not automatically revert managed settings at ${result.file} (${result.reason}).",
                result.commands,
            )
        }
    }

    private fun reportUninstalled(result: ManagedUninstallResult.Uninstalled) {
        val how = if (result.usedSudo) "using sudo" else "directly"
        val kind = if (result.dropIn) "drop-in " else ""
        val verb = when {
            result.removedFile -> "removed"
            result.restoredPrior -> "restored previous"
            else -> "stripped Splice keys from"
        }
        output.line("splice: $verb managed settings ${kind}at ${result.file} ($how).")
        result.backup?.let { output.line("splice: backed up previous managed settings to $it.") }
        output.line("splice: $AFTER_CHANGE.")
    }

    private fun reportRevertCommands(headline: String, commands: List<String>) {
        output.line(headline)
        commands.forEach { output.line("  $it") }
    }

    /** splice's configuration taken out of Desktop's library, its helper removed, and the record left off, which [done]
     *  says; [failed] is said, with why, when a file stops that, and uninstall goes on. */
    private fun takeOut(done: String?, failed: String) {
        Cancellables.runCatchingCancellable {
            app.takeOut(includeIsolated = true)
            records.update { it.copy(on = false) }
        }.fold(
            onSuccess = { if (done != null) output.line(done) },
            onFailure = {
                output.line(
                    "splice: $failed: ${config.library}: ${SafeFailureText.render(it)}; " +
                        "`splice desktop off` takes it out",
                )
            },
        )
    }
}

private const val TOOK_OUT = "splice: took splice's configuration out of Claude Desktop; quit and reopen Claude " +
    "Desktop: it opens on your claude.ai login again."

// What uninstall says of an older splice's door, before the place in Desktop and the names, which splice can't remove.
private const val STILL_SET = "splice: Claude Desktop's Code tab still has splice's variables; remove them in"
