// NEW: desktop-antigravity. `splice desktop wrapper [--print | --check]`: the settings Claude Desktop's Code tab needs
// from outside splice. Desktop starts a Code tab session through a process wrapper only when Claude Code's managed
// settings name one (`processWrapper`); splice's Desktop configuration already turns the wrapper on
// (`claudeCodeProcessWrapperEnabled`, written by `splice desktop on`), but the managed files are the administrator's,
// root-owned, and splice never writes them. It also needs `parentSettingsBehavior` "merge" in the source that wins.
// Both verbs say the same things, from WrapperSettings, which the doctor and the upgrade item say too: what is wanted,
// what splice read and which file holds each key, the places it could not read, what Desktop does (only as the
// condition), and the file to edit. `--print` (the default) also shows the wanted keys as a file, and the commands
// that put it in place only where nothing is at its path and no drop-in was read. `--check` exits 0 where the
// launcher is laid, starts seats in the seatd group splice.toml's `[desktop] seat_group` names (none where it names
// none), and the files splice read, merged, name it, and 1 otherwise: it confirms no more than that.
package splice.setup.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.client.ManagedSettings
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopLaunchToml
import splice.desktop.setup.DesktopPrograms
import splice.setup.capability.AFTER_CHANGE
import splice.setup.capability.WrapperSettings
import splice.topology.TopologyStatePaths
import java.nio.file.Path

/** The wrapper settings for the splice [env] names, said on [out], with what goes wrong on [err]: Claude Code's
 *  [managed] settings on [osName] (a test's own folder where one is given). */
internal class DesktopWrapper(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val osName: String = System.getProperty(OS_NAME).orEmpty(),
    private val managed: ManagedSettings = ManagedSettings(osName),
    private val installer: ManagedSettingsInstaller = ManagedSettingsInstaller(env, SudoRunner(err), osName, managed),
) {
    private val windows = osName.lowercase().startsWith("windows")
    private val programs: DesktopPrograms get() = DesktopPrograms(TopologyStatePaths(env).current().stateDir, env)
    private val launch: Path get() = programs.launch

    fun run(args: List<String>): Int = when (args) {
        emptyList<String>(), listOf(WRAPPER_PRINT_FLAG) -> show(settings())
        listOf(WRAPPER_CHECK_FLAG) -> check(settings())
        listOf(WRAPPER_INSTALL_FLAG) -> install()
        listOf(WRAPPER_UNINSTALL_FLAG) -> uninstall()
        else -> {
            err.line(
                "usage: splice desktop wrapper [$WRAPPER_PRINT_FLAG | $WRAPPER_CHECK_FLAG | " +
                    "$WRAPPER_INSTALL_FLAG | $WRAPPER_UNINSTALL_FLAG]",
            )
            LAUNCH_USAGE_EXIT
        }
    }

    private fun uninstall(): Int = when (val result = installer.uninstall(launch)) {
        ManagedUninstallResult.NotInstalled -> {
            out.line("splice: no Splice managed settings wrapper found to remove.")
            0
        }
        is ManagedUninstallResult.Uninstalled -> printUninstalled(result)
        is ManagedUninstallResult.ManualRequired -> printInstallError(
            "automatic managed settings revert requires manual action: ${result.reason}",
            result.commands,
        )
        is ManagedUninstallResult.Failed -> printInstallError(
            "failed to revert managed settings at ${result.file}: ${result.reason}",
            result.commands,
        )
    }

    private fun printUninstalled(result: ManagedUninstallResult.Uninstalled): Int {
        val mode = if (result.usedSudo) "using sudo" else "directly"
        val kind = if (result.dropIn) "drop-in " else ""
        val verb = when {
            result.removedFile -> "removed"
            result.restoredPrior -> "restored previous"
            else -> "stripped Splice keys from"
        }
        out.line("splice: $verb managed settings ${kind}at ${result.file} ($mode).")
        result.backup?.let { out.line("splice: backed up previous managed settings to $it.") }
        out.line("splice: $AFTER_CHANGE.")
        return 0
    }

    private fun install(): Int = when (val result = installer.install(launch)) {
        is ManagedInstallResult.AlreadyCurrent -> {
            out.line("splice: managed settings at ${result.files.joinToString(" and ")} already hold both Splice keys.")
            0
        }
        is ManagedInstallResult.Installed -> printInstalled(result)
        is ManagedInstallResult.ManualRequired -> printInstallError(
            "automatic managed settings merge requires manual action: ${result.reason}",
            result.commands,
        )
        is ManagedInstallResult.Failed -> printInstallError(
            "failed to install managed settings at ${result.file}: ${result.reason}",
            result.commands,
        )
    }

    private fun printInstalled(result: ManagedInstallResult.Installed): Int {
        val mode = if (result.usedSudo) "using sudo" else "directly"
        val kind = if (result.dropIn) "drop-in " else ""
        out.line("splice: installed managed settings ${kind}at ${result.file} ($mode).")
        result.backup?.let { out.line("splice: backed up previous managed settings to $it.") }
        out.line("splice: $AFTER_CHANGE.")
        return 0
    }

    private fun printInstallError(message: String, commands: List<String>): Int {
        err.line("splice: $message.")
        commands.forEach { out.line("  $it") }
        return 1
    }

    private fun settings() = WrapperSettings(managed.reading(env), launch)

    private fun show(settings: WrapperSettings): Int {
        out.line("Claude Code's managed settings need both of these keys:")
        out.line(PRETTY.encodeToString(JsonObject.serializer(), settings.wanted()))
        out.line("")
        settings.facts().forEach { out.line("${it.replaceFirstChar(Char::uppercase)}.") }
        settings.step()?.let { out.line("What to do: $it.") }
        if (!settings.right) {
            commands(settings)
            out.line("${AFTER_CHANGE.replaceFirstChar(Char::uppercase)}.")
        }
        return 0
    }

    /** How to put the main file in place where it is to be created whole, or how to edit each file to change. */
    private fun commands(settings: WrapperSettings) {
        val file = settings.file
        when {
            !settings.creates && windows -> out.line("  Edit each file named above in an editor run as administrator.")
            !settings.creates -> settings.edits().keys.forEach { out.line("  For example: sudoedit '$it'") }
            windows -> {
                out.line("  Save the text above as managed-settings.json and, in a terminal run as administrator:")
                out.line("  New-Item -ItemType Directory -Force '${file.parent}'")
                out.line("  Copy-Item managed-settings.json '$file'")
            }
            else -> {
                out.line("  Save the text above as managed-settings.json and run:")
                out.line("  sudo mkdir -p '${file.parent}' && sudo install -m 0644 managed-settings.json '$file'")
            }
        }
    }

    /** The same things as [print], each line marked; 0 where the launcher is laid, starts seats in the seatd group
     *  splice.toml names, and the merged files name it. */
    private fun check(settings: WrapperSettings): Int {
        (listOf(settings.wantedLine()) + settings.facts()).forEach { out.line("splice: $it.") }
        settings.pointed()?.let { out.line("splice: what to do: $it.") }
        val group = seatGroup(settings)?.also { out.line("splice: $it.") }
        val current = settings.starts && settings.laid
        return if (current && group == null) 0 else 1
    }

    /** What keeps the laid launcher from starting seats in the seatd group splice.toml names; null where nothing does
     *  or no launcher is laid, which the facts already say. */
    private fun seatGroup(settings: WrapperSettings): String? {
        if (!settings.laid) return null
        val toml = DesktopLaunchToml(env)
        toml.seatGroupFault()?.let { return "splice.toml's $it; splice refuses to start until it is fixed" }
        if (programs.seatGroupLaid()) return null
        val stale = toml.seatGroup()?.let { "does not start seats in seatd group \"$it\", as splice.toml names" }
            ?: "starts seats in a seatd group splice.toml no longer names"
        return "$launch $stale: run `splice desktop on` to lay it again"
    }
}

private val PRETTY = Json { prettyPrint = true }

private const val WRAPPER_PRINT_FLAG = "--print"
private const val WRAPPER_CHECK_FLAG = "--check"
private const val WRAPPER_INSTALL_FLAG = "--install"
private const val WRAPPER_UNINSTALL_FLAG = "--uninstall"
