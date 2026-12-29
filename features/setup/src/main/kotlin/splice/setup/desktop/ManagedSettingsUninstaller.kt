// NEW: safe uninstall/revert for Splice's managed settings keys (`processWrapper` and `parentSettingsBehavior`).
// Never touches an unrelated administrator `processWrapper`, never deletes unrelated org/admin keys, and creates a
// timestamped backup before removing or rewriting any file. Falls back cleanly to copy-pasteable manual revert steps.
package splice.setup.desktop

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.client.PARENT_SETTINGS_KEY
import splice.client.PARENT_SETTINGS_MERGE
import splice.client.PROCESS_WRAPPER_KEY
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class ManagedSettingsUninstaller(private val installer: ManagedSettingsInstaller) {
    /** Reverts Splice's managed wrapper in drop-in `99-splice.json` and/or main `managed-settings.json`. */
    fun uninstall(launch: Path, allowSudo: Boolean = true): ManagedUninstallResult = try {
        val main = installer.managed.file
        val dropIn = main.resolveSibling(MANAGED_DROP_IN_FOLDER).resolve(MANAGED_SPLICE_DROP_IN)
        val first = revert(dropIn, launch, allowSudo)
        if (first == null || first is ManagedUninstallResult.Uninstalled) {
            revert(main, launch, allowSudo) ?: first ?: ManagedUninstallResult.NotInstalled
        } else {
            first
        }
    } catch (failure: IOException) {
        ManagedUninstallResult.Failed(installer.managed.file, SafeFailureText.render(failure), listOf(RETRY_UNINSTALL))
    }

    /** [target] reverted, planned again each time it changed before the plan was applied; null where Splice's wrapper
     *  is not in it. */
    private fun revert(target: Path, launch: Path, allowSudo: Boolean): ManagedUninstallResult? {
        while (Files.exists(target)) {
            val held = installer.read(target) ?: return unreadable(target)
            val plan = planForObject(target, held, launch) ?: return null
            val result = applyPlan(plan, allowSudo)
            if (result != null) return result
        }
        return null
    }

    /** A main file Splice can't read is the organisation's; the drop-in is always Splice's own. */
    private fun unreadable(target: Path): ManagedUninstallResult? {
        if (target == installer.managed.file) return null
        return ManagedUninstallResult.ManualRequired(
            target,
            "$target exists but could not be read as a JSON object",
            manualCommands(target, removeFile = false, backup = installer.backupFor(target)),
        )
    }

    private fun planForObject(
        target: Path,
        held: ManagedText,
        launch: Path,
    ): RevertPlan? {
        val current = held.wrapper ?: return null
        if (!installer.priorStore.sameWrapperPath(current, launch.toString())) return null
        val prior = installer.priorStore.find(target)
        return when {
            prior == null -> planWithoutPrior(target, held)
            installer.priorStore.recognizes(prior, current) -> planFromPrior(target, held, prior)
            else -> null
        }
    }

    private fun planFromPrior(
        target: Path,
        held: ManagedText,
        prior: ManagedSettingsPrior,
    ): RevertPlan {
        val existing = held.settings
        val remaining = LinkedHashMap<String, JsonElement>(existing)
        remaining.remove(PROCESS_WRAPPER_KEY)
        prior.settings[PROCESS_WRAPPER_KEY]?.let { remaining[PROCESS_WRAPPER_KEY] = it }
        if (JsonScalars.str(existing, PARENT_SETTINGS_KEY) == PARENT_SETTINGS_MERGE) {
            remaining.remove(PARENT_SETTINGS_KEY)
            prior.settings[PARENT_SETTINGS_KEY]?.let { remaining[PARENT_SETTINGS_KEY] = it }
        }
        val removeFile = !prior.existed && remaining.isEmpty()
        val json = if (removeFile) null else installer.formatJson(JsonObject(remaining))
        return RevertPlan(target, ManagedBefore(held.text, installer.backupFor(target)), json, prior.restoresValue())
    }

    private fun planWithoutPrior(target: Path, held: ManagedText): RevertPlan {
        val remaining = LinkedHashMap<String, JsonElement>(held.settings)
        remaining.remove(PROCESS_WRAPPER_KEY)
        val remainingObj = JsonObject(remaining)
        val spliceOnly = remaining.isEmpty() || (
            remaining.size == 1 &&
                JsonScalars.str(remainingObj, PARENT_SETTINGS_KEY) == PARENT_SETTINGS_MERGE
            )
        val json = if (spliceOnly) null else installer.formatJson(remainingObj)
        return RevertPlan(target, ManagedBefore(held.text, installer.backupFor(target)), json, restoredPrior = false)
    }

    /** [plan] applied; null where the file changed since it was planned. */
    private fun applyPlan(plan: RevertPlan, allowSudo: Boolean): ManagedUninstallResult? {
        val target = plan.target
        val commands = manualCommands(target, plan.json == null, plan.before.backup)
        val direct = installer.directWritable(target)
        val barred = installer.barred("reverting $target", direct, allowSudo)
        if (barred != null) return ManagedUninstallResult.ManualRequired(target, barred, commands)
        val edit = ManagedEdit(target, plan.before, plan.json)
        val write = if (direct) installer.writes.directly(edit) else installer.writes.withSudo(edit)
        return try {
            when (write.end) {
                ManagedWriteEnd.CHANGED -> null
                ManagedWriteEnd.FAILED -> ManagedUninstallResult.Failed(target, write.reason, commands)
                ManagedWriteEnd.DONE -> {
                    installer.priorStore.remove(target)
                    ManagedUninstallResult.Uninstalled(
                        file = target,
                        backup = plan.before.backup,
                        removedFile = plan.json == null,
                        usedSudo = !direct,
                        dropIn = target != installer.managed.file,
                        restoredPrior = plan.restoredPrior,
                    )
                }
            }
        } finally {
            write.finish()
        }
    }

    private fun manualCommands(target: Path, removeFile: Boolean, backup: Path): List<String> = when {
        installer.windows && removeFile -> listOf(
            "Run as Administrator in PowerShell to back up and remove '$target':",
            "Copy-Item -LiteralPath ${powerShellWord(target)} -Destination ${powerShellWord(backup)} " +
                "-ErrorAction Stop; if ($?) { Remove-Item -LiteralPath ${powerShellWord(target)} }",
        )
        installer.windows -> listOf(
            "As administrator, restore both prior managed keys from the installation backup in '$target' " +
                "(preserving all other keys).",
        )
        removeFile -> listOf(
            RETRY_UNINSTALL,
            "Or back up and remove '$target' manually:",
            "sudo cp -p '$target' '$backup' && sudo rm -f '$target'",
        )
        else -> listOf(
            RETRY_UNINSTALL,
            "Or restore the prior wrapper and parent policy from the installation backup in '$target':",
            "sudo cp -p '$target' '$backup' && sudoedit '$target'",
        )
    }

    private fun powerShellWord(path: Path): String = "'" + path.toString().replace("'", "''") + "'"

    /** [target] rewritten to [json], or removed where that is null. */
    private data class RevertPlan(
        val target: Path,
        val before: ManagedBefore,
        val json: String?,
        val restoredPrior: Boolean,
    )
}

private const val RETRY_UNINSTALL = "splice desktop wrapper --uninstall"
