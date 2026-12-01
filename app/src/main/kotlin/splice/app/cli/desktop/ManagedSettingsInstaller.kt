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
import splice.core.util.SecureFile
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

    /** Installs or merges `processWrapper` and `parentSettingsBehavior: "merge"` for [launch]. */
    fun install(launch: Path, allowSudo: Boolean = true): ManagedInstallResult {
        val reading = managed.reading(env)
        val wrapper = WrapperSettings(reading, launch)
        if (wrapper.right) return ManagedInstallResult.AlreadyCurrent(managed.file)
        return try {
            when (val plan = buildPlan(reading, wrapper, launch)) {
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

    private fun buildPlan(reading: ManagedReading, wrapper: WrapperSettings, launch: Path): WritePlan {
        val dropInConflict = wrapper.edits().keys.any { it != managed.file }
        val state = reading.state
        val mainBlocked = state == ManagedFile.Unreadable || state is ManagedFile.Unlistable
        return when {
            mainBlocked || dropInConflict -> dropInPlan(launch, mainBlocked)
            state is ManagedFile.Read -> {
                val merged = mergeJson(state.settings, launch)
                val prior = priorStore.capture(managed.file, state.settings, launch)
                WritePlan.Ready(managed.file, backupFor(managed.file), merged, dropIn = false, prior = prior)
            }
            else -> {
                val merged = INSTALL_JSON.encodeToString(JsonObject.serializer(), wrapper.wanted()) + "\n"
                val prior = priorStore.capture(managed.file, existing = null, launch = launch)
                WritePlan.Ready(managed.file, backup = null, json = merged, dropIn = false, prior = prior)
            }
        }
    }

    private fun dropInPlan(launch: Path, mainBlocked: Boolean): WritePlan {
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
            val backup = if (existed) backupFor(target) else null
            val prior = priorStore.capture(target, existing.takeIf { existed }, launch)
            WritePlan.Ready(target, backup, mergeJson(existing, launch), dropIn = true, prior = prior)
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
        writeManagedFile(plan.target, plan.json)
        priorStore.save(plan.target, plan.prior)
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
            val exit = runner(command)
            if (exit.code == 0) {
                priorStore.save(plan.target, plan.prior)
                ManagedInstallResult.Installed(plan.target, backup, usedSudo = true, dropIn = plan.dropIn)
            } else {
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
