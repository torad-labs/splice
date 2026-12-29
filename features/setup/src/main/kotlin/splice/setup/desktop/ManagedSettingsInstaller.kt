// NEW: safe installer/merger for Claude Code's managed settings (`processWrapper` and `parentSettingsBehavior`).
// Never clobbers existing administrator keys: creates a timestamped backup and merges only the two Splice keys. It is
// installed only once the merged files give both keys: a drop-in read later can still set them to something else.
// Falls back to `managed-settings.d/99-splice.json` when the main file is org-owned/unreadable and drop-ins exist,
// or returns exact manual merge instructions.
package splice.setup.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import splice.setup.capability.WrapperSettings
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

public class ManagedSettingsInstaller(
    private val env: EnvReader,
    runner: PrivilegeRunner,
    private val osName: String = System.getProperty(INSTALL_OS_NAME).orEmpty(),
    internal val managed: ManagedSettings = ManagedSettings(osName),
    private val timestamp: BackupTimestamp = BackupTimestamp(ManagedSettingsOs::backupStampNow),
    internal val directWritable: DirectWritableProbe = DirectWritableProbe(ManagedSettingsOs::canWriteDirectly),
    stateDir: Path = TopologyStatePaths(env).current().stateDir,
) {
    internal val windows: Boolean = osName.lowercase().startsWith("windows")
    internal val priorStore: ManagedSettingsPriorStore = ManagedSettingsPriorStore(stateDir)
    internal val writes: ManagedSettingsWrite = ManagedSettingsWrite(runner, stateDir)

    /** Installs or merges `processWrapper` and `parentSettingsBehavior: "merge"` for [launch]. When [replaceForeign] is
     *  false (automatic installs from `desktop on` or side-by-side launch), an existing non-Splice `processWrapper` is
     *  never overwritten silently, in whichever file sets it. */
    public fun install(
        launch: Path,
        allowSudo: Boolean = true,
        replaceForeign: Boolean = true,
    ): ManagedInstallResult {
        while (true) {
            val result = attempt(launch, allowSudo, replaceForeign)
            if (result != null) return result
        }
    }

    /** Reverts or removes Splice's managed wrapper keys for [launch], preserving all unrelated admin policy. */
    public fun uninstall(launch: Path, allowSudo: Boolean = true): ManagedUninstallResult =
        ManagedSettingsUninstaller(this).uninstall(launch, allowSudo)

    /** Copy-pasteable commands to apply the managed settings manually later, in each file that has to change. */
    public fun manualCommands(launch: Path): List<String> {
        val wrapper = WrapperSettings(managed.reading(env), launch)
        val file = managed.file
        return when {
            windows -> wrapper.edits().flatMap { (target, keys) ->
                listOf(
                    "Run as Administrator in PowerShell to merge into '$target':",
                    wantedText(wrapper, keys),
                    "New-Item -ItemType Directory -Force '${target.parent}'",
                )
            }
            wrapper.creates -> listOf(
                INSTALL_COMMAND,
                "Or create '$file' manually with:",
                INSTALL_JSON.encodeToString(JsonObject.serializer(), wrapper.wanted()),
                "sudo mkdir -p '${file.parent}' && sudo install -m 0644 managed-settings.json '$file'",
            )
            else -> listOf(INSTALL_COMMAND, "Or edit by hand:") + wrapper.edits().flatMap { (target, keys) ->
                listOf(
                    "Merge into '$target' (preserving all other keys):",
                    wantedText(wrapper, keys),
                    "sudoedit '$target'",
                )
            }
        }
    }

    private fun wantedText(wrapper: WrapperSettings, keys: List<String>): String =
        INSTALL_JSON.encodeToString(JsonObject.serializer(), JsonObject(wrapper.wanted().filterKeys { it in keys }))

    /** One plan made and applied; null where the file changed in between, so the plan no longer fits it. */
    private fun attempt(launch: Path, allowSudo: Boolean, replaceForeign: Boolean): ManagedInstallResult? {
        val reading = managed.reading(env)
        val wrapper = WrapperSettings(reading, launch)
        if (wrapper.right) return ManagedInstallResult.AlreadyCurrent(wrapper.holders)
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

    private fun buildPlan(
        reading: ManagedReading,
        wrapper: WrapperSettings,
        launch: Path,
        replaceForeign: Boolean,
    ): WritePlan {
        val holder = reading.held(PROCESS_WRAPPER_KEY)?.file
        val foreign = if (replaceForeign || holder == null) {
            null
        } else {
            foreignPlan(holder, wrapper.configuredWrapper, launch)
        }
        val mainBlocked = reading.state == ManagedFile.Unreadable || reading.state is ManagedFile.Unlistable
        return when {
            foreign != null -> foreign
            mainBlocked || wrapper.edits().keys.any { it != managed.file } ->
                dropInPlan(wrapper, launch, replaceForeign)
            else -> planFile(managed.file, dropIn = false, launch, replaceForeign)
        }
    }

    private fun foreignPlan(file: Path, current: String?, launch: Path): WritePlan.Manual? {
        if (current == null || !priorStore.isForeign(file, current, launch)) return null
        return WritePlan.Manual(
            file,
            "$file already sets processWrapper to '$current' (not owned by Splice); " +
                "run `$INSTALL_COMMAND` to replace it with backup and automatic restore",
        )
    }

    private fun planFile(target: Path, dropIn: Boolean, launch: Path, replaceForeign: Boolean): WritePlan {
        val held = if (Files.exists(target)) {
            read(target) ?: return WritePlan.Manual(target, "$target exists but could not be read as a JSON object")
        } else {
            null
        }
        val foreign = if (replaceForeign) null else foreignPlan(target, held?.wrapper, launch)
        if (foreign != null) return foreign
        val before = held?.let { ManagedBefore(it.text, backupFor(target)) }
        val edit = ManagedEdit(target, before, mergeJson(held?.settings.orEmpty(), launch))
        return WritePlan.Ready(edit, dropIn, priorStore.capture(target, held?.settings, launch))
    }

    private fun dropInPlan(wrapper: WrapperSettings, launch: Path, replaceForeign: Boolean): WritePlan {
        val folder = managed.file.resolveSibling(MANAGED_DROP_IN_FOLDER)
        val later = wrapper.edits().keys.firstOrNull {
            it.parent == folder && it.fileName.toString() > MANAGED_SPLICE_DROP_IN
        }
        return when {
            !Files.isDirectory(folder) -> WritePlan.Manual(
                managed.file,
                "${managed.file} is unreadable or org-owned and no $MANAGED_DROP_IN_FOLDER directory exists",
            )
            later != null -> WritePlan.Manual(
                later,
                "$later is read after $MANAGED_SPLICE_DROP_IN, so what it sets wins over Splice's keys there",
            )
            else -> planFile(folder.resolve(MANAGED_SPLICE_DROP_IN), dropIn = true, launch, replaceForeign)
        }
    }

    private fun applyPlan(plan: WritePlan.Ready, launch: Path, allowSudo: Boolean): ManagedInstallResult? {
        val target = plan.edit.target
        val direct = directWritable(target)
        val barred = barred("writing $target", direct, allowSudo)
        if (barred != null) return ManagedInstallResult.ManualRequired(target, barred, manualCommands(launch))
        val priorBefore = priorStore.find(target)
        priorStore.save(target, plan.prior)
        val write = if (direct) writes.directly(plan.edit) else writes.withSudo(plan.edit)
        return try {
            settled(plan, write, launch, usedSudo = !direct) ?: run {
                priorStore.restoreIfUnchanged(target, launch, wrapperIn(target), priorBefore)
                notInstalled(plan, write, launch)
            }
        } finally {
            write.finish()
        }
    }

    /** Why this [change] is left to the person; null where Splice may make it, itself ([direct]) or with `sudo`. */
    internal fun barred(change: String, direct: Boolean, allowSudo: Boolean): String? = when {
        direct -> null
        windows -> "$change requires administrator privileges on Windows"
        allowSudo -> null
        else -> "$change requires administrator privileges"
    }

    /** The install as done, where the write ended well and the files Claude Code merges now give both keys. */
    private fun settled(
        plan: WritePlan.Ready,
        write: ManagedWrite,
        launch: Path,
        usedSudo: Boolean,
    ): ManagedInstallResult? {
        if (write.end != ManagedWriteEnd.DONE || !WrapperSettings(managed.reading(env), launch).right) return null
        return ManagedInstallResult.Installed(plan.edit.target, plan.edit.before?.backup, usedSudo, plan.dropIn)
    }

    private fun notInstalled(plan: WritePlan.Ready, write: ManagedWrite, launch: Path): ManagedInstallResult? {
        val target = plan.edit.target
        val reason = when (write.end) {
            ManagedWriteEnd.CHANGED -> return null
            ManagedWriteEnd.FAILED -> write.reason
            ManagedWriteEnd.DONE -> {
                val holding = WrapperSettings(managed.reading(env), launch).edits().keys.joinToString(" and ")
                val kept = plan.edit.before?.let { "; the previous settings are in ${it.backup}" }.orEmpty()
                "$target was changed, but $holding still does not give Claude Code Splice's keys$kept"
            }
        }
        return ManagedInstallResult.Failed(target, reason, manualCommands(launch))
    }

    private fun wrapperIn(target: Path): String? = target.takeIf(Files::isRegularFile)?.let(::read)?.wrapper

    private fun mergeJson(existing: Map<String, JsonElement>, launch: Path): String {
        val merged = LinkedHashMap<String, JsonElement>(existing)
        merged[PROCESS_WRAPPER_KEY] = JsonPrimitive(launch.toString())
        merged[PARENT_SETTINGS_KEY] = JsonPrimitive(PARENT_SETTINGS_MERGE)
        return formatJson(JsonObject(merged))
    }

    internal fun formatJson(obj: JsonObject): String =
        INSTALL_JSON.encodeToString(JsonObject.serializer(), obj) + "\n"

    /** The settings in [file] and the text they were read from; null where it can't be read as a JSON object. */
    internal fun read(file: Path): ManagedText? = try {
        val text = Files.readString(file)
        JsonScalars.strictObjectOrNull(Json, text, lastKeyWins = true)?.let { ManagedText(text, it) }
    } catch (failure: IOException) {
        HandledFailures.record("cli.managed_settings_installer.read_json", failure)
        null
    }

    /** A name no other backup has, also within the same second. */
    internal fun backupFor(target: Path): Path {
        val id = UUID.randomUUID().toString().take(BACKUP_ID_CHARS)
        return target.resolveSibling("${target.fileName}$BACKUP_SUFFIX${timestamp()}-$id")
    }

    private sealed class WritePlan {
        data class Ready(
            val edit: ManagedEdit,
            val dropIn: Boolean,
            val prior: ManagedSettingsPrior,
        ) : WritePlan()

        data class Manual(val file: Path, val reason: String) : WritePlan()
    }
}

/** A managed settings file as it was read: its [text], and the [settings] in it. */
internal data class ManagedText(val text: String, val settings: JsonObject) {
    val wrapper: String? get() = JsonScalars.str(settings, PROCESS_WRAPPER_KEY)
}

private val INSTALL_JSON = Json { prettyPrint = true }

private const val INSTALL_OS_NAME = "os.name"
internal const val MANAGED_DROP_IN_FOLDER = "managed-settings.d"
internal const val MANAGED_SPLICE_DROP_IN = "99-splice.json"
private const val INSTALL_COMMAND = "splice desktop wrapper --install"
private const val BACKUP_SUFFIX = ".splice-backup-"
private const val BACKUP_ID_CHARS = 8
