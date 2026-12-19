// NEW: safe installer/merger for Claude Code's managed settings (`processWrapper` and `parentSettingsBehavior`).
// Never clobbers existing administrator keys: creates a timestamped backup and merges only the two Splice keys.
// Falls back to `managed-settings.d/99-splice.json` when the main file is org-owned/unreadable and drop-ins exist,
// or returns exact manual merge instructions.
package splice.app.cli.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.app.capability.WrapperSettings
import splice.client.ManagedFile
import splice.client.ManagedReading
import splice.client.ManagedSettings
import splice.client.PARENT_SETTINGS_KEY
import splice.client.PARENT_SETTINGS_MERGE
import splice.client.PROCESS_WRAPPER_KEY
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

internal class ManagedSettingsInstaller(
    private val env: EnvReader = EnvReader(System::getenv),
    private val osName: String = System.getProperty(INSTALL_OS_NAME).orEmpty(),
    internal val managed: ManagedSettings = ManagedSettings(osName),
    internal val runner: PrivilegeRunner = PrivilegeRunner(ManagedSettingsOs::runPrivileged),
    internal val timestamp: BackupTimestamp = BackupTimestamp(ManagedSettingsOs::backupStampNow),
    internal val directWritable: DirectWritableProbe = DirectWritableProbe(ManagedSettingsOs::canWriteDirectly),
    internal val stateDir: Path = TopologyStatePaths(env).current().stateDir,
) {
    internal val windows: Boolean = osName.lowercase().startsWith("windows")
    internal val priorStore: ManagedSettingsPriorStore = ManagedSettingsPriorStore(stateDir)

    /** Installs or merges `processWrapper` and `parentSettingsBehavior: "merge"` for [launch]. When [replaceForeign] is
     *  false (automatic installs from `desktop on` or side-by-side launch), an existing non-Splice `processWrapper` is
     *  never overwritten silently. */
    fun install(
        launch: Path,
        allowSudo: Boolean = true,
        replaceForeign: Boolean = true,
    ): ManagedInstallResult {
        val reading = managed.reading(env)
        val wrapper = WrapperSettings(reading, launch)
        if (wrapper.right) return ManagedInstallResult.AlreadyCurrent(managed.file)
        return try {
            when (val plan = buildPlan(reading, wrapper, launch, replaceForeign)) {
                is WritePlan.Manual ->
                    ManagedInstallResult.ManualRequired(plan.file, plan.reason, manualCommands(launch))
                is WritePlan.Ready -> applyPlan(plan, launch, allowSudo)
            }
        } catch (failure: IOException) {
            ManagedInstallResult.Failed(managed.file, SafeFailureText.render(failure), manualCommands(launch))
        }
    }

    /** Reverts or removes Splice's managed wrapper keys for [launch], preserving all unrelated admin policy. */
    fun uninstall(launch: Path, allowSudo: Boolean = true): ManagedUninstallResult =
        ManagedSettingsUninstaller(this).uninstall(launch, allowSudo)

    /** Copy-pasteable commands to apply the managed settings manually later. */
    fun manualCommands(launch: Path): List<String> {
        val file = managed.file
        val reading = managed.reading(env)
        val wrapper = WrapperSettings(reading, launch)
        val pretty = INSTALL_JSON.encodeToString(JsonObject.serializer(), wrapper.wanted())
        return when {
            windows -> listOf(
                "Run as Administrator in PowerShell to merge into '$file':",
                pretty,
                "New-Item -ItemType Directory -Force '${file.parent}'",
            )
            wrapper.creates -> listOf(
                "splice desktop wrapper --install",
                "Or create '$file' manually with:",
                pretty,
                "sudo mkdir -p '${file.parent}' && sudo install -m 0644 managed-settings.json '$file'",
            )
            else -> listOf(
                "splice desktop wrapper --install",
                "Or merge these keys into '$file' (preserving all other keys):",
                pretty,
                "sudoedit '$file'",
            )
        }
    }

    private fun buildPlan(
        reading: ManagedReading,
        wrapper: WrapperSettings,
        launch: Path,
        replaceForeign: Boolean,
    ): WritePlan {
        val dropInConflict = wrapper.edits().keys.any { it != managed.file }
        val state = reading.state
        val mainBlocked = state == ManagedFile.Unreadable || state is ManagedFile.Unlistable
        return when {
            mainBlocked || dropInConflict -> dropInPlan(launch, mainBlocked, replaceForeign)
            state is ManagedFile.Read ->
                planExisting(PlanTarget(managed.file, dropIn = false), state.settings, launch, replaceForeign)
            else -> {
                val merged = INSTALL_JSON.encodeToString(JsonObject.serializer(), wrapper.wanted()) + "\n"
                val prior = priorStore.capture(managed.file, existing = null, launch = launch)
                WritePlan.Ready(managed.file, backup = null, json = merged, dropIn = false, prior = prior)
            }
        }
    }

    private fun planExisting(
        target: PlanTarget,
        existing: JsonObject,
        launch: Path,
        replaceForeign: Boolean,
    ): WritePlan {
        val foreign = if (replaceForeign) null else priorStore.foreignWrapper(target.file, existing, launch)
        if (foreign != null) {
            return WritePlan.Manual(
                target.file,
                "${target.file} already sets processWrapper to '$foreign' (not owned by Splice); " +
                    "run `splice desktop wrapper --install` to replace it with backup and automatic restore",
            )
        }
        val backup = if (target.existed) backupFor(target.file) else null
        val prior = priorStore.capture(target.file, existing.takeIf { target.existed }, launch)
        return WritePlan.Ready(target.file, backup, mergeJson(existing, launch), dropIn = target.dropIn, prior = prior)
    }

    private fun dropInPlan(launch: Path, mainBlocked: Boolean, replaceForeign: Boolean): WritePlan {
        val dropInDir = managed.file.parent?.resolve(MANAGED_DROP_IN_FOLDER)
        if (dropInDir == null || !Files.isDirectory(dropInDir)) {
            val why = if (mainBlocked) {
                "${managed.file} is unreadable or org-owned and no $MANAGED_DROP_IN_FOLDER directory exists"
            } else {
                "an existing drop-in under $MANAGED_DROP_IN_FOLDER overrides Splice's keys"
            }
            return WritePlan.Manual(managed.file, why)
        }
        val target = dropInDir.resolve(MANAGED_SPLICE_DROP_IN)
        val existed = Files.exists(target)
        val existing = if (existed) readJsonObject(target) else EMPTY_OBJECT
        return if (existing == null) {
            WritePlan.Manual(target, "$target exists but could not be parsed as a JSON object")
        } else {
            planExisting(PlanTarget(target, dropIn = true, existed = existed), existing, launch, replaceForeign)
        }
    }

    private fun applyPlan(plan: WritePlan.Ready, launch: Path, allowSudo: Boolean): ManagedInstallResult = when {
        directWritable(plan.target) -> writeDirectly(plan, launch)
        windows -> ManagedInstallResult.ManualRequired(
            plan.target,
            "writing ${plan.target} requires administrator privileges on Windows",
            manualCommands(launch),
        )
        !allowSudo -> ManagedInstallResult.ManualRequired(
            plan.target,
            "writing ${plan.target} requires administrator privileges",
            manualCommands(launch),
        )
        else -> writeWithSudo(plan, launch)
    }

    private fun writeDirectly(plan: WritePlan.Ready, launch: Path): ManagedInstallResult = try {
        val backup = plan.backup?.takeIf { Files.exists(plan.target) }
        if (backup != null) writeManagedFile(backup, Files.readString(plan.target))
        priorStore.save(plan.target, plan.prior)
        writeManagedFile(plan.target, plan.json)
        ManagedInstallResult.Installed(plan.target, backup, usedSudo = false, dropIn = plan.dropIn)
    } catch (failure: IOException) {
        ManagedInstallResult.Failed(plan.target, SafeFailureText.render(failure), manualCommands(launch))
    }

    private fun writeWithSudo(plan: WritePlan.Ready, launch: Path): ManagedInstallResult {
        val staged = stateDir.resolve(".managed-settings-stage-${timestamp()}.json")
        return try {
            writeManagedFile(staged, plan.json)
            val backup = plan.backup?.takeIf { Files.exists(plan.target) }
            val command = ManagedSettingsOs.buildSudoCommand(plan.target, staged, backup)
            val priorBefore = priorStore.find(plan.target)
            priorStore.save(plan.target, plan.prior)
            val exit = runner(command)
            if (exit.code == 0) {
                ManagedInstallResult.Installed(plan.target, backup, usedSudo = true, dropIn = plan.dropIn)
            } else {
                val live = plan.target.takeIf(Files::isRegularFile)?.let(::readJsonObject)
                    ?.let { JsonScalars.str(it, PROCESS_WRAPPER_KEY) }
                priorStore.restoreIfUnchanged(plan.target, launch, live, priorBefore)
                val detail = exit.output.trim().ifEmpty { "sudo exited with code ${exit.code}" }
                ManagedInstallResult.Failed(plan.target, detail, manualCommands(launch))
            }
        } catch (failure: IOException) {
            ManagedInstallResult.Failed(plan.target, SafeFailureText.render(failure), manualCommands(launch))
        } finally {
            try {
                Files.deleteIfExists(staged)
            } catch (failure: IOException) {
                HandledFailures.record("cli.managed_settings_installer.delete_staged", failure)
            }
        }
    }

    private fun mergeJson(existing: JsonObject, launch: Path): String {
        val merged = LinkedHashMap<String, JsonElement>(existing)
        merged[PROCESS_WRAPPER_KEY] = JsonPrimitive(launch.toString())
        merged[PARENT_SETTINGS_KEY] = JsonPrimitive(PARENT_SETTINGS_MERGE)
        return formatJson(JsonObject(merged))
    }

    internal fun formatJson(obj: JsonObject): String =
        INSTALL_JSON.encodeToString(JsonObject.serializer(), obj) + "\n"

    internal fun readJsonObject(file: Path): JsonObject? = try {
        JsonScalars.strictObjectOrNull(Json, Files.readString(file), lastKeyWins = true)
    } catch (failure: IOException) {
        HandledFailures.record("cli.managed_settings_installer.read_json", failure)
        null
    }

    internal fun backupFor(target: Path): Path =
        target.resolveSibling("${target.fileName}$BACKUP_SUFFIX${timestamp()}")

    internal fun writeManagedFile(path: Path, text: String) {
        SecureFile.writeAtomic(path, text, MANAGED_FILE_MODE)
    }

    private data class PlanTarget(val file: Path, val dropIn: Boolean, val existed: Boolean = true)

    private sealed class WritePlan {
        data class Ready(
            val target: Path,
            val backup: Path?,
            val json: String,
            val dropIn: Boolean,
            val prior: ManagedSettingsPrior,
        ) : WritePlan()

        data class Manual(val file: Path, val reason: String) : WritePlan()
    }
}

private val INSTALL_JSON = Json { prettyPrint = true }
private val EMPTY_OBJECT = JsonObject(emptyMap())

// 0644: readable by Claude Desktop and Claude Code, writable by owner/root.
private val MANAGED_FILE_MODE = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OTHERS_READ,
)

private const val INSTALL_OS_NAME = "os.name"
internal const val MANAGED_DROP_IN_FOLDER = "managed-settings.d"
internal const val MANAGED_SPLICE_DROP_IN = "99-splice.json"
private const val BACKUP_SUFFIX = ".splice-backup-"
