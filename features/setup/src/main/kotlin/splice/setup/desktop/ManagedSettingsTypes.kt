// NEW: result types, privilege seams, and OS helpers for `ManagedSettingsInstaller`.
package splice.setup.desktop

import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.process.ProcessRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Exit status and output of a privileged install helper command. */
public data class PrivilegeExit(val code: Int, val output: String)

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
    public data class AlreadyCurrent(val file: Path) : ManagedInstallResult()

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
    ) : ManagedUninstallResult()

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
        val process = ProcessRunner().interactive(command).start()
        val code = process.waitFor()
        PrivilegeExit(code, "")
    } catch (failure: IOException) {
        PrivilegeExit(1, SafeFailureText.render(failure))
    } catch (failure: InterruptedException) {
        HandledFailures.record("cli.managed_settings.run_privileged", failure)
        PrivilegeExit(1, "interrupted while running sudo")
    }

    public fun buildSudoCommand(target: Path, staged: Path, backup: Path?): List<String> {
        val parent = target.parent?.toString().orEmpty()
        return if (backup != null) {
            listOf(
                "sudo",
                "sh",
                "-c",
                SUDO_BACKUP_AND_INSTALL,
                "_",
                parent,
                staged.toString(),
                target.toString(),
                backup.toString(),
            )
        } else {
            listOf(
                "sudo",
                "sh",
                "-c",
                SUDO_INSTALL_ONLY,
                "_",
                parent,
                staged.toString(),
                target.toString(),
            )
        }
    }

    public fun buildSudoRemoveCommand(target: Path, backup: Path): List<String> = listOf(
        "sudo",
        "sh",
        "-c",
        SUDO_BACKUP_AND_REMOVE,
        "_",
        target.toString(),
        backup.toString(),
    )
}

private val BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
private const val SUDO_INSTALL_ONLY = "mkdir -p \"\$1\" && install -m 0644 \"\$2\" \"\$3\""
private const val SUDO_BACKUP_AND_INSTALL =
    "mkdir -p \"\$1\" && cp -p \"\$3\" \"\$4\" && install -m 0644 \"\$2\" \"\$3\""
private const val SUDO_BACKUP_AND_REMOVE = "cp -p \"\$1\" \"\$2\" && rm -f \"\$1\""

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
