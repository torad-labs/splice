// NEW: safe uninstall/revert for Splice's managed settings keys (`processWrapper` and `parentSettingsBehavior`).
// Never touches an unrelated administrator `processWrapper`, never deletes unrelated org/admin keys, and creates a
// timestamped backup before removing or rewriting any file. Falls back cleanly to copy-pasteable manual revert steps.
package splice.app.cli.desktop

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.client.PARENT_SETTINGS_KEY
import splice.client.PARENT_SETTINGS_MERGE
import splice.client.PROCESS_WRAPPER_KEY
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class ManagedSettingsUninstaller(private val installer: ManagedSettingsInstaller) {
    /** Reverts Splice's managed wrapper in drop-in `99-splice.json` and/or main `managed-settings.json`. */
    fun uninstall(launch: Path, allowSudo: Boolean = true): ManagedUninstallResult = try {
        when (val dropInPlan = planDropIn(launch)) {
            is RevertPlan.Manual -> ManagedUninstallResult.ManualRequired(
                dropInPlan.file,
                dropInPlan.reason,
                manualCommands(dropInPlan.file, removeFile = false, backup = installer.backupFor(dropInPlan.file)),
            )
            is RevertPlan.Ready -> applyPlans(listOfNotNull(dropInPlan, planMain(launch)), allowSudo)
            null -> applyPlans(listOfNotNull(planMain(launch)), allowSudo)
        }
    } catch (failure: IOException) {
        ManagedUninstallResult.Failed(installer.managed.file, SafeFailureText.render(failure), listOf(RETRY_UNINSTALL))
    }

    private fun applyPlans(plans: List<RevertPlan.Ready>, allowSudo: Boolean): ManagedUninstallResult {
        var last: ManagedUninstallResult = ManagedUninstallResult.NotInstalled
        for (plan in plans) {
            val result = applyPlan(plan, allowSudo)
            if (result !is ManagedUninstallResult.Uninstalled) return result
            last = result
        }
        return last
    }

    private fun planDropIn(launch: Path): RevertPlan? {
        val target = installer.managed.file.parent
            ?.resolve(MANAGED_DROP_IN_FOLDER)
            ?.resolve(MANAGED_SPLICE_DROP_IN)
            ?.takeIf(Files::exists)
            ?: return null
        val existing = installer.readJsonObject(target)
        return if (existing == null) {
            RevertPlan.Manual(target, "$target exists but could not be read as a JSON object")
        } else {
            planForObject(target, existing, launch, dropIn = true)
        }
    }

    private fun planMain(launch: Path): RevertPlan.Ready? {
        val target = installer.managed.file
        if (!Files.exists(target)) return null
        val existing = installer.readJsonObject(target) ?: return null
        return planForObject(target, existing, launch, dropIn = false)
    }

    private fun planForObject(
        target: Path,
        existing: JsonObject,
        launch: Path,
        dropIn: Boolean,
    ): RevertPlan.Ready? {
        val current = JsonScalars.str(existing, PROCESS_WRAPPER_KEY) ?: return null
        if (!installer.priorStore.sameWrapperPath(current, launch.toString())) return null
        val prior = installer.priorStore.find(target)?.takeIf {
            installer.priorStore.sameWrapperPath(current, it.installedWrapper)
        }
        return if (prior != null) {
            planFromPrior(target, existing, prior, dropIn)
        } else {
            planWithoutPrior(target, existing, dropIn)
        }
    }

    private fun planFromPrior(
        target: Path,
        existing: JsonObject,
        prior: ManagedSettingsPrior,
        dropIn: Boolean,
    ): RevertPlan.Ready {
        val remaining = LinkedHashMap<String, JsonElement>(existing)
        remaining.remove(PROCESS_WRAPPER_KEY)
        prior.settings[PROCESS_WRAPPER_KEY]?.let { remaining[PROCESS_WRAPPER_KEY] = it }
        if (JsonScalars.str(existing, PARENT_SETTINGS_KEY) == PARENT_SETTINGS_MERGE) {
            remaining.remove(PARENT_SETTINGS_KEY)
            prior.settings[PARENT_SETTINGS_KEY]?.let { remaining[PARENT_SETTINGS_KEY] = it }
        }
        val removeFile = !prior.existed && remaining.isEmpty()
        val json = if (removeFile) null else installer.formatJson(JsonObject(remaining))
        return RevertPlan.Ready(
            target = target,
            backup = installer.backupFor(target),
            json = json,
            removeFile = removeFile,
            dropIn = dropIn,
            restoredPrior = prior.restoresValue(),
        )
    }

    private fun planWithoutPrior(target: Path, existing: JsonObject, dropIn: Boolean): RevertPlan.Ready {
        val remaining = LinkedHashMap<String, JsonElement>(existing)
        remaining.remove(PROCESS_WRAPPER_KEY)
        val remainingObj = JsonObject(remaining)
        val spliceOnly = remaining.isEmpty() || (
            remaining.size == 1 &&
                JsonScalars.str(remainingObj, PARENT_SETTINGS_KEY) == PARENT_SETTINGS_MERGE
            )
        val json = if (spliceOnly) null else installer.formatJson(remainingObj)
        return RevertPlan.Ready(
            target = target,
            backup = installer.backupFor(target),
            json = json,
            removeFile = spliceOnly,
            dropIn = dropIn,
            restoredPrior = false,
        )
    }

    private fun applyPlan(plan: RevertPlan.Ready, allowSudo: Boolean): ManagedUninstallResult = when {
        installer.directWritable(plan.target) -> applyDirectly(plan)
        installer.windows -> ManagedUninstallResult.ManualRequired(
            plan.target,
            "reverting ${plan.target} requires administrator privileges on Windows",
            manualCommands(plan.target, plan.removeFile, plan.backup),
        )
        !allowSudo -> ManagedUninstallResult.ManualRequired(
            plan.target,
            "reverting ${plan.target} requires administrator privileges",
            manualCommands(plan.target, plan.removeFile, plan.backup),
        )
        else -> applyWithSudo(plan)
    }

    private fun applyDirectly(plan: RevertPlan.Ready): ManagedUninstallResult = try {
        installer.writeManagedFile(plan.backup, Files.readString(plan.target))
        if (plan.removeFile) {
            Files.deleteIfExists(plan.target)
        } else {
            val content = plan.json ?: error("non-removal revert plan must carry rewritten JSON")
            installer.writeManagedFile(plan.target, content)
        }
        installer.priorStore.remove(plan.target)
        ManagedUninstallResult.Uninstalled(
            file = plan.target,
            backup = plan.backup,
            removedFile = plan.removeFile,
            usedSudo = false,
            dropIn = plan.dropIn,
            restoredPrior = plan.restoredPrior,
        )
    } catch (failure: IOException) {
        ManagedUninstallResult.Failed(
            plan.target,
            SafeFailureText.render(failure),
            manualCommands(plan.target, plan.removeFile, plan.backup),
        )
    }

    private fun applyWithSudo(plan: RevertPlan.Ready): ManagedUninstallResult = if (plan.removeFile) {
        runSudoRemove(plan)
    } else {
        runSudoRewrite(plan)
    }

    private fun runSudoRemove(plan: RevertPlan.Ready): ManagedUninstallResult {
        val command = ManagedSettingsOs.buildSudoRemoveCommand(plan.target, plan.backup)
        val exit = installer.runner(command)
        return if (exit.code == 0) {
            installer.priorStore.remove(plan.target)
            ManagedUninstallResult.Uninstalled(
                file = plan.target,
                backup = plan.backup,
                removedFile = true,
                usedSudo = true,
                dropIn = plan.dropIn,
                restoredPrior = plan.restoredPrior,
            )
        } else {
            val detail = exit.output.trim().ifEmpty { "sudo exited with code ${exit.code}" }
            ManagedUninstallResult.Failed(
                plan.target,
                detail,
                manualCommands(plan.target, removeFile = true, backup = plan.backup),
            )
        }
    }

    private fun runSudoRewrite(plan: RevertPlan.Ready): ManagedUninstallResult {
        val staged = installer.stateDir.resolve(".managed-settings-stage-${installer.timestamp()}.json")
        return try {
            val content = plan.json ?: error("non-removal revert plan must carry rewritten JSON")
            installer.writeManagedFile(staged, content)
            val command = ManagedSettingsOs.buildSudoCommand(plan.target, staged, plan.backup)
            val exit = installer.runner(command)
            if (exit.code == 0) {
                installer.priorStore.remove(plan.target)
                ManagedUninstallResult.Uninstalled(
                    file = plan.target,
                    backup = plan.backup,
                    removedFile = false,
                    usedSudo = true,
                    dropIn = plan.dropIn,
                    restoredPrior = plan.restoredPrior,
                )
            } else {
                val detail = exit.output.trim().ifEmpty { "sudo exited with code ${exit.code}" }
                ManagedUninstallResult.Failed(
                    plan.target,
                    detail,
                    manualCommands(plan.target, removeFile = false, backup = plan.backup),
                )
            }
        } catch (failure: IOException) {
            ManagedUninstallResult.Failed(
                plan.target,
                SafeFailureText.render(failure),
                manualCommands(plan.target, removeFile = false, backup = plan.backup),
            )
        } finally {
            try {
                Files.deleteIfExists(staged)
            } catch (failure: IOException) {
                HandledFailures.record("cli.managed_settings_uninstaller.delete_staged", failure)
            }
        }
    }

    private fun manualCommands(target: Path, removeFile: Boolean, backup: Path): List<String> = when {
        installer.windows && removeFile -> listOf(
            "Run as Administrator in PowerShell to back up and remove '$target':",
            "Copy-Item '$target' '$backup'; Remove-Item '$target'",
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

    private sealed class RevertPlan {
        data class Ready(
            val target: Path,
            val backup: Path,
            val json: String?,
            val removeFile: Boolean,
            val dropIn: Boolean,
            val restoredPrior: Boolean,
        ) : RevertPlan()

        data class Manual(val file: Path, val reason: String) : RevertPlan()
    }
}

private const val RETRY_UNINSTALL = "splice desktop wrapper --uninstall"
