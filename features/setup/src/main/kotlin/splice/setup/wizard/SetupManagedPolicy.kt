// NEW: guided interactive installation of Claude Code's managed policy (`processWrapper` + `parentSettingsBehavior`).
// Shared across `splice setup`, `splice setup --update`, `splice desktop on`, and `splice launch claude-desktop`.
package splice.setup.wizard

import splice.client.ManagedSettings
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopCodeLaunch
import splice.desktop.setup.DesktopPrograms
import splice.setup.capability.AFTER_CHANGE
import splice.setup.capability.WrapperSettings
import splice.setup.desktop.ManagedInstallResult
import splice.setup.desktop.ManagedSettingsInstaller
import splice.setup.desktop.ManagedUninstallResult
import splice.setup.desktop.SudoRunner
import splice.terminal.Choice
import splice.terminal.ChoicePrompt
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** Outcome of offering guided managed-policy setup. */
internal enum class ManagedPolicyOutcome {
    ALREADY_SET,
    INSTALLED,
    MANUAL_SHOWN,
    SKIPPED,
    FAILED,
    NON_INTERACTIVE,
}

internal class SetupManagedPolicy(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val recovery: ChoicePrompt,
    private val managed: ManagedSettings = ManagedSettings(),
    private val installer: ManagedSettingsInstaller = ManagedSettingsInstaller(env, SudoRunner(out), managed = managed),
) {
    private val selection get() = DesktopCodeLaunch(env, TopologyStatePaths(env).current().stateDir, managed)

    fun native(): Boolean = selection.native()

    /** True when managed settings already hold both `processWrapper` for [launch] and merge policy. */
    public fun isCurrent(
        launch: Path = DesktopPrograms(TopologyStatePaths(env).current().stateDir).launch,
    ): Boolean = WrapperSettings(managed.reading(env), launch).right

    /** Installs or merges Splice's Code-tab wrapper automatically without a separate opt-in menu.
     *  Writes directly when writable, uses `sudo` when [allowSudo] is true, and prints exact manual commands
     *  when privileges are unavailable, a foreign processWrapper is already set, or installation fails. */
    public fun install(
        launch: Path = DesktopPrograms(TopologyStatePaths(env).current().stateDir).launch,
        allowSudo: Boolean = true,
        knownSettings: WrapperSettings? = null,
        replaceForeign: Boolean = false,
    ): ManagedPolicyOutcome {
        if (skipWrapper()) return ManagedPolicyOutcome.SKIPPED
        val current = knownSettings ?: WrapperSettings(managed.reading(env), launch)
        if (current.right) return ManagedPolicyOutcome.ALREADY_SET
        return installNow(launch, allowSudo = allowSudo, replaceForeign = replaceForeign)
    }

    /** Checks managed settings for [launch] and guides the user to install, view manual commands, or skip. */
    public fun offer(
        launch: Path = DesktopPrograms(TopologyStatePaths(env).current().stateDir).launch,
        gapSummary: String? = null,
        knownSettings: WrapperSettings? = null,
    ): ManagedPolicyOutcome {
        val current = knownSettings ?: WrapperSettings(managed.reading(env), launch)
        if (current.right) return ManagedPolicyOutcome.ALREADY_SET
        if (skipWrapper()) return ManagedPolicyOutcome.SKIPPED
        if (!gapSummary.isNullOrBlank()) out.line(gapSummary)
        val choice = recovery.choose(
            "Claude Desktop needs managed settings (${current.file}) for processWrapper and merge policy:",
            POLICY_OPTIONS,
            defaultIndex = 0,
        )
        return when (choice) {
            null -> {
                out.line("To install or merge managed settings later, run: splice desktop wrapper --install")
                ManagedPolicyOutcome.NON_INTERACTIVE
            }
            0 -> installNow(launch, replaceForeign = true)
            1 -> showManual(launch)
            else -> skip()
        }
    }

    private fun skipWrapper(): Boolean {
        val choice = selection
        val reason = when {
            choice.native() ->
                "Using native Claude Code through the gateway. Set [desktop] code_launcher = " +
                    "\"managed\" for seatd and live harness switching."
            choice.requiresNative ->
                "Desktop kept the managed launcher because machine policy takes precedence."
            else -> return false
        }
        out.line(reason)
        return true
    }

    private fun installNow(
        launch: Path,
        allowSudo: Boolean = true,
        replaceForeign: Boolean = true,
    ): ManagedPolicyOutcome =
        when (val result = installer.install(launch, allowSudo = allowSudo, replaceForeign = replaceForeign)) {
            is ManagedInstallResult.AlreadyCurrent -> {
                out.line("Managed settings at ${result.files.joinToString(" and ")} already hold both Splice keys.")
                ManagedPolicyOutcome.ALREADY_SET
            }
            is ManagedInstallResult.Installed -> reportInstalled(result)
            is ManagedInstallResult.ManualRequired -> reportFallback(
                "Automatic merge was skipped: ${result.reason}. $WRAPPER_MISSING_IMPACT",
                result.commands,
                ManagedPolicyOutcome.MANUAL_SHOWN,
                mentionRestart = true,
            )
            is ManagedInstallResult.Failed -> reportFallback(
                "Could not install managed settings (${result.reason}). $WRAPPER_MISSING_IMPACT",
                result.commands,
                ManagedPolicyOutcome.FAILED,
                mentionRestart = false,
            )
        }

    private fun reportInstalled(result: ManagedInstallResult.Installed): ManagedPolicyOutcome {
        val how = if (result.usedSudo) MODE_SUDO else MODE_DIRECT
        val kind = if (result.dropIn) KIND_DROP_IN else ""
        out.line("Installed managed settings ${kind}at ${result.file} ($how).")
        result.backup?.let { out.line("Backed up previous managed settings to $it.") }
        out.line(AFTER_CHANGE_SENTENCE)
        return ManagedPolicyOutcome.INSTALLED
    }

    private fun reportFallback(
        headline: String,
        commands: List<String>,
        outcome: ManagedPolicyOutcome,
        mentionRestart: Boolean,
    ): ManagedPolicyOutcome {
        out.line(headline)
        commands.forEach { out.line("  $it") }
        if (mentionRestart) out.line(AFTER_CHANGE_SENTENCE)
        return outcome
    }

    private fun showManual(launch: Path): ManagedPolicyOutcome {
        out.line("Run later to configure managed settings:")
        installer.manualCommands(launch).forEach { out.line("  $it") }
        out.line(AFTER_CHANGE_SENTENCE)
        return ManagedPolicyOutcome.MANUAL_SHOWN
    }

    /** Reverts Splice's managed wrapper if installed, or prints manual revert commands without throwing. */
    public fun revert(
        launch: Path = DesktopPrograms(TopologyStatePaths(env).current().stateDir).launch,
        allowSudo: Boolean = true,
    ): ManagedUninstallResult {
        val result = installer.uninstall(launch, allowSudo = allowSudo)
        when (result) {
            ManagedUninstallResult.NotInstalled -> Unit
            is ManagedUninstallResult.Uninstalled -> reportUninstalled(result)
            is ManagedUninstallResult.ManualRequired -> reportRevertFallback(
                "Managed settings at ${result.file} still name Splice's wrapper (${result.reason}).",
                result.commands,
            )
            is ManagedUninstallResult.Failed -> reportRevertFallback(
                "Could not automatically revert managed settings at ${result.file} (${result.reason}).",
                result.commands,
            )
        }
        return result
    }

    private fun reportUninstalled(result: ManagedUninstallResult.Uninstalled) {
        val how = if (result.usedSudo) MODE_SUDO else MODE_DIRECT
        val kind = if (result.dropIn) KIND_DROP_IN else ""
        val verb = when {
            result.removedFile -> "Removed"
            result.restoredPrior -> "Restored previous"
            else -> "Stripped Splice keys from"
        }
        out.line("$verb managed settings ${kind}at ${result.file} ($how).")
        result.backup?.let { out.line("Backed up previous managed settings to $it.") }
        out.line(AFTER_CHANGE_SENTENCE)
    }

    private fun reportRevertFallback(headline: String, commands: List<String>) {
        out.line(headline)
        commands.forEach { out.line("  $it") }
    }

    private fun skip(): ManagedPolicyOutcome {
        out.line(
            "Skipped managed policy for now; run `splice desktop wrapper --install` anytime to enable " +
                "Code-tab Gemini/live-switch and clear the Desktop policy warning.",
        )
        return ManagedPolicyOutcome.SKIPPED
    }
}

private const val MODE_SUDO = "using sudo"
private const val MODE_DIRECT = "directly"
private const val KIND_DROP_IN = "drop-in "
private const val WRAPPER_MISSING_IMPACT =
    "The Code-tab wrapper was not installed; Chat will use Splice, but the Code tab needs " +
        "`splice desktop wrapper --install`."
private val AFTER_CHANGE_SENTENCE = "${AFTER_CHANGE.replaceFirstChar(Char::uppercase)}."

private val POLICY_OPTIONS = listOf(
    Choice("Install/merge managed policy now (uses sudo, backs up existing file)"),
    Choice("Show exact command to run manually later"),
    Choice(
        "Skip for now (Claude Desktop will show a policy warning and Code-tab Gemini/live-switch stays off)",
    ),
)
