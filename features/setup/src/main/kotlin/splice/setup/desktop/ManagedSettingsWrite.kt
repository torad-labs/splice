// NEW: the one way Splice changes a Claude Code managed settings file, directly or under `sudo`. A change carries the
// text it was planned from: where the file holds anything else by then, nothing is written and the caller plans again,
// so an administrator's edit made meanwhile (while `sudo` waits for a password, say) is never dropped. The file is
// copied to its own backup first, and the new one is moved into place whole, so a write that fails leaves the old one.
package splice.setup.desktop

import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID

/** What a managed settings file held when a change to it was planned, and where that is backed up. */
internal data class ManagedBefore(val text: String, val backup: Path)

/** A change to [target], from [before] (null: there was no file) to [after] (null: the file is removed). */
internal data class ManagedEdit(val target: Path, val before: ManagedBefore?, val after: String?)

/** How a write ended. [CHANGED]: the file no longer held what the change was planned from, and nothing was written. */
internal enum class ManagedWriteEnd { DONE, CHANGED, FAILED }

internal data class ManagedWrite(
    val end: ManagedWriteEnd,
    val reason: String = "",
    private val interruption: InterruptedException? = null,
) {
    /** Hands back an interrupt that came while the change was made. For the last step: an interrupted thread can't
     *  write files, and what the change did has to be recorded first. */
    fun finish() {
        if (interruption != null) HandledFailures.record("cli.managed_settings.run_privileged", interruption)
    }
}

internal class ManagedSettingsWrite(private val runner: PrivilegeRunner, private val stateDir: Path) {
    fun directly(edit: ManagedEdit): ManagedWrite = try {
        val held = if (Files.exists(edit.target)) Files.readString(edit.target) else null
        if (held != edit.before?.text) {
            ManagedWrite(ManagedWriteEnd.CHANGED)
        } else {
            edit.before?.let { writeManagedFile(it.backup, it.text) }
            if (edit.after == null) Files.delete(edit.target) else writeManagedFile(edit.target, edit.after)
            ManagedWrite(ManagedWriteEnd.DONE)
        }
    } catch (failure: IOException) {
        ManagedWrite(ManagedWriteEnd.FAILED, SafeFailureText.render(failure))
    }

    fun withSudo(edit: ManagedEdit): ManagedWrite {
        val stage = "$STAGE_PREFIX${UUID.randomUUID()}"
        val after = stateDir.resolve("$stage.json")
        val before = stateDir.resolve("$stage-before.json")
        return try {
            edit.after?.let { writeManagedFile(after, it) }
            edit.before?.let { writeManagedFile(before, it.text) }
            val exit = runner(sudoCommand(edit, after, before))
            when (exit.code) {
                0 -> ManagedWrite(ManagedWriteEnd.DONE, interruption = exit.interruption)
                CHANGED_EXIT -> ManagedWrite(ManagedWriteEnd.CHANGED, interruption = exit.interruption)
                else -> {
                    val reason = exit.output.trim().ifEmpty { "sudo exited with code ${exit.code}" }
                    ManagedWrite(ManagedWriteEnd.FAILED, reason, exit.interruption)
                }
            }
        } catch (failure: IOException) {
            ManagedWrite(ManagedWriteEnd.FAILED, SafeFailureText.render(failure))
        } finally {
            listOf(after, before).forEach(::deleteStage)
        }
    }

    private fun sudoCommand(edit: ManagedEdit, after: Path, before: Path): List<String> {
        val script = when {
            edit.after == null -> SUDO_BACKUP_AND_REMOVE
            edit.before == null -> SUDO_INSTALL_ONLY
            else -> SUDO_BACKUP_AND_INSTALL
        }
        val existing = edit.before?.let { listOf(it.backup, before) }.orEmpty()
        return listOf("sudo", "sh", "-c", script, "_") +
            (listOf(edit.target.parent, after, edit.target) + existing).map(Path::toString)
    }

    private fun deleteStage(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (failure: IOException) {
            HandledFailures.record("cli.managed_settings.delete_staged", failure)
        }
    }

    private fun writeManagedFile(path: Path, text: String) {
        SecureFile.writeAtomic(path, text, MANAGED_FILE_MODE)
    }
}

// 0644: readable by Claude Desktop and Claude Code, writable by owner/root.
private val MANAGED_FILE_MODE = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OTHERS_READ,
)

private const val STAGE_PREFIX = ".managed-settings-stage-"

// The scripts' own exit for "the file is no longer what the change was planned from"; sudo's own failures are 1.
private const val CHANGED_EXIT = 75

// $1 the folder, $2 the new text, $3 the file, and where the file existed: $4 its backup, $5 the text the change was
// planned from.
private const val SUDO_ABSENT = "set -e; [ ! -e \"\$3\" ] || exit $CHANGED_EXIT; "
private const val SUDO_UNCHANGED =
    "set -e; [ \"\$(cat \"\$5\"; echo .)\" = \"\$(cat \"\$3\"; echo .)\" ] || exit $CHANGED_EXIT; "
private const val SUDO_SWAP = "new=\"\$3.splice-new-\$\$\"; " +
    "install -m 0644 \"\$2\" \"\$new\" && mv -f \"\$new\" \"\$3\" || { rm -f \"\$new\"; exit 1; }"
private const val SUDO_INSTALL_ONLY = "${SUDO_ABSENT}mkdir -p \"\$1\"; $SUDO_SWAP"
private const val SUDO_BACKUP_AND_INSTALL = "${SUDO_UNCHANGED}cp -p \"\$3\" \"\$4\"; $SUDO_SWAP"
private const val SUDO_BACKUP_AND_REMOVE = "${SUDO_UNCHANGED}cp -p \"\$3\" \"\$4\"; rm -f \"\$3\""
