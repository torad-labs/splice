// NEW: result types, privilege seams, and OS helpers for `ManagedSettingsInstaller`.
package splice.setup.desktop

import splice.core.terminal.TerminalOutput
import splice.core.util.SafeFailureText
import splice.setup.capability.AFTER_CHANGE
import splice.storage.process.ProcessRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Exit status and output of a privileged install helper command, and an interrupt that came while it ran. */
public data class PrivilegeExit(
    val code: Int,
    val output: String,
    val interruption: InterruptedException? = null,
)

/** Runs an external command (such as `sudo sh -c ...`) to install a root-owned managed settings file. */
public fun interface PrivilegeRunner {
    public operator fun invoke(command: List<String>): PrivilegeExit
}

/** Produces a filesystem-safe UTC timestamp suffix for managed settings backups. */
public fun interface BackupTimestamp {
    public operator fun invoke(): String
}

/** Checks whether the current process can write [target] directly without privilege escalation. */
public fun interface DirectWritableProbe {
    public operator fun invoke(target: Path): Boolean
}

/** Result of installing or merging Claude Code's managed settings for Splice. */
public sealed class ManagedInstallResult {
    /** Both keys are set as wanted, by [files]. */
    public data class AlreadyCurrent(val files: List<Path>) : ManagedInstallResult()

    public data class Installed(
        public val file: Path,
        public val backup: Path?,
        public val usedSudo: Boolean,
        public val dropIn: Boolean,
    ) : ManagedInstallResult()

    public data class ManualRequired(
        public val file: Path,
        public val reason: String,
        public val commands: List<String>,
    ) : ManagedInstallResult()

    public data class Failed(
        public val file: Path,
        public val reason: String,
        public val commands: List<String>,
    ) : ManagedInstallResult()
}

/** Result of reverting or removing Splice's managed settings keys. */
public sealed class ManagedUninstallResult {
    public data object NotInstalled : ManagedUninstallResult()

    public data class Uninstalled(
        public val file: Path,
        public val backup: Path?,
        public val removedFile: Boolean,
        public val usedSudo: Boolean,
        public val dropIn: Boolean,
        public val restoredPrior: Boolean = false,
    ) : ManagedUninstallResult() {
        /** What was done, a line each, as `splice desktop wrapper --uninstall` and `splice uninstall` say it. */
        internal fun said(): List<String> {
            val how = if (usedSudo) "using sudo" else "directly"
            val kind = if (dropIn) "drop-in " else ""
            val verb = when {
                removedFile -> "removed"
                restoredPrior -> "restored previous"
                else -> "stripped Splice keys from"
            }
            return listOfNotNull(
                "splice: $verb managed settings ${kind}at $file ($how).",
                backup?.let { "splice: backed up previous managed settings to $it." },
                "splice: $AFTER_CHANGE.",
            )
        }
    }

    public data class ManualRequired(
        public val file: Path,
        public val reason: String,
        public val commands: List<String>,
    ) : ManagedUninstallResult()

    public data class Failed(
        public val file: Path,
        public val reason: String,
        public val commands: List<String>,
    ) : ManagedUninstallResult()
}

internal object ManagedSettingsOs {
    public fun backupStampNow(): String = BACKUP_STAMP.format(Instant.now())

    public fun canWriteDirectly(target: Path): Boolean {
        val abs = target.toAbsolutePath()
        if (Files.exists(abs)) {
            return Files.isWritable(abs) && abs.parent?.let(Files::isWritable) == true
        }
        val ancestor = generateSequence(abs.parent) { it.parent }.firstOrNull(Files::exists)
        return ancestor != null && Files.isDirectory(ancestor) && Files.isWritable(ancestor)
    }

    public fun runPrivileged(command: List<String>, said: TerminalOutput): PrivilegeExit = try {
        said.line(SUDO_WHY)
        settled(ProcessRunner().interactive(command).start())
    } catch (failure: IOException) {
        PrivilegeExit(1, SafeFailureText.render(failure))
    }

    /** Waits for [process] to end, through an interrupt too: until then it can still change the settings. */
    private fun settled(process: Process): PrivilegeExit {
        var interruption: InterruptedException? = null
        while (true) {
            try {
                return PrivilegeExit(process.waitFor(), "", interruption)
            } catch (failure: InterruptedException) {
                interruption = failure
            }
        }
    }
}

private val BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

// Said before sudo runs, on install and on removal alike: sudo's own prompt is a bare "Password:", and a person who
// is asked for their computer's password with no reason given has no way to tell what it is for.
private const val SUDO_WHY =
    "splice: sudo may ask for this computer's password next. Splice uses it once, to change Claude Code's " +
        "administrator settings file, where the wrapper that lets Claude Desktop's Code tab run on Splice is set. " +
        "A settings file already there is backed up first."

/** Runs the command under `sudo`, once why it asks is said on [said]. */
internal class SudoRunner(private val said: TerminalOutput) : PrivilegeRunner {
    override fun invoke(command: List<String>): PrivilegeExit = ManagedSettingsOs.runPrivileged(command, said)
}
