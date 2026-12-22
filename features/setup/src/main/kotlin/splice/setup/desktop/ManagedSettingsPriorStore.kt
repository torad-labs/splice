// NEW: preserves pre-existing managed-settings keys (`processWrapper`, `parentSettingsBehavior`) before Splice
// overwrites them so `splice desktop off` / `ManagedSettingsUninstaller` restores them verbatim instead of
// stripping an administrator's wrapper or deleting a pre-existing file.
package splice.setup.desktop

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.client.PARENT_SETTINGS_KEY
import splice.client.PROCESS_WRAPPER_KEY
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

/** What a managed settings file held before Splice installed its wrapper there. */
@Serializable
internal data class ManagedSettingsPrior(
    public val existed: Boolean,
    public val settings: JsonObject,
    @SerialName("installed_wrapper") public val installedWrapper: String? = null,
    @SerialName("previous_wrapper") public val previousWrapper: String? = null,
) {
    /** Whether reverting restores a prior key value rather than only stripping Splice's keys. */
    public fun restoresValue(): Boolean = settings.isNotEmpty()
}

@Serializable
internal data class ManagedSettingsPriorBook(
    val entries: Map<String, ManagedSettingsPrior> = emptyMap(),
)

internal class ManagedSettingsPriorStore(stateDir: Path) {
    private val ownStateDir: Path = stateDir.toAbsolutePath().normalize()
    private val file: Path = stateDir.resolve(MANAGED_PRIOR_FILE)

    public fun find(target: Path): ManagedSettingsPrior? = readBook().entries[keyOf(target)]

    /** Captures the pre-install state of [target], preserving an earlier recorded prior when Splice is only
     *  re-writing its own previously installed wrapper. */
    public fun capture(target: Path, existing: JsonObject?, launch: Path): ManagedSettingsPrior {
        val held = find(target)
        val currentWrapper = existing?.let { JsonScalars.str(it, PROCESS_WRAPPER_KEY) }
        if (held != null && recognizes(held, currentWrapper)) {
            return held.copy(installedWrapper = launch.toString(), previousWrapper = currentWrapper)
        }
        val keys = existing.orEmpty().filterKeys { it == PROCESS_WRAPPER_KEY || it == PARENT_SETTINGS_KEY }
        return ManagedSettingsPrior(
            existed = existing != null,
            settings = JsonObject(keys),
            installedWrapper = launch.toString(),
        )
    }

    public fun save(target: Path, prior: ManagedSettingsPrior) {
        update(target, prior)
    }

    public fun remove(target: Path) {
        update(target, null)
    }

    /** Rolls back a pre-saved prior receipt when a privileged write exited non-zero without switching to [launch]. */
    public fun restoreIfUnchanged(
        target: Path,
        launch: Path,
        liveWrapper: String?,
        priorBefore: ManagedSettingsPrior?,
    ) {
        if (sameWrapperPath(liveWrapper, launch.toString())) return
        update(target, priorBefore)
    }

    private fun update(target: Path, prior: ManagedSettingsPrior?) {
        Files.createDirectories(file.toAbsolutePath().parent)
        TopologyFileLock.held(file) {
            val current = readBook().entries
            val key = keyOf(target)
            val next = if (prior == null) current - key else current + (key to prior)
            when {
                next == current -> Unit
                next.isEmpty() -> Files.deleteIfExists(file)
                else -> writeBook(ManagedSettingsPriorBook(next))
            }
        }
    }

    /** The policy write may have stopped on either side of the last switch. Only those two paths are ours. */
    public fun recognizes(prior: ManagedSettingsPrior, path: String?): Boolean =
        sameWrapperPath(path, prior.installedWrapper) || sameWrapperPath(path, prior.previousWrapper)

    public fun sameWrapperPath(first: String?, second: String?): Boolean {
        if (first == null || second == null) return false
        if (first == second) return true
        return try {
            Path.of(first).toAbsolutePath().normalize() == Path.of(second).toAbsolutePath().normalize()
        } catch (failure: InvalidPathException) {
            HandledFailures.record("cli.managed_settings_prior.parse_path", failure)
            false
        }
    }

    /** Returns the existing `processWrapper` value when it is owned by someone other than Splice; null otherwise. */
    public fun foreignWrapper(target: Path, existing: JsonObject, launch: Path): String? {
        val current = JsonScalars.str(existing, PROCESS_WRAPPER_KEY)?.takeIf(String::isNotBlank) ?: return null
        val prior = find(target)
        val ours = sameWrapperPath(current, launch.toString()) ||
            (prior != null && recognizes(prior, current)) ||
            isSpliceLaunchPath(current)
        return if (ours) null else current
    }

    private fun isSpliceLaunchPath(value: String): Boolean = try {
        val path = Path.of(value).toAbsolutePath().normalize()
        path == ownStateDir.resolve(PRIOR_DESKTOP_LAUNCH_NAME) || hasSpliceLaunchMarker(path)
    } catch (failure: InvalidPathException) {
        HandledFailures.record("cli.managed_settings_prior.parse_wrapper", failure)
        false
    }

    private fun hasSpliceLaunchMarker(path: Path): Boolean = try {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            false
        } else {
            val head = Files.newInputStream(path).use { it.readNBytes(LAUNCH_MARKER_BYTES).decodeToString() }
            "SPLICE_FOREGROUND_OWNER" in head || "CLAUDE_SPLICE_DESKTOP" in head
        }
    } catch (failure: IOException) {
        HandledFailures.record("cli.managed_settings_prior.read_wrapper", failure)
        false
    }

    private fun keyOf(target: Path): String = target.toAbsolutePath().normalize().toString()

    private fun readBook(): ManagedSettingsPriorBook {
        if (Files.notExists(file)) return ManagedSettingsPriorBook()
        return try {
            PRIOR_JSON.decodeFromString(ManagedSettingsPriorBook.serializer(), Files.readString(file))
        } catch (failure: SerializationException) {
            throw IOException("Cannot restore settings from $file: invalid record", failure)
        }
    }

    private fun writeBook(book: ManagedSettingsPriorBook) {
        SecureFile.writeAtomic0600(file, PRIOR_JSON.encodeToString(ManagedSettingsPriorBook.serializer(), book))
    }
}

private val PRIOR_JSON = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
    explicitNulls = false
}
private const val MANAGED_PRIOR_FILE = "managed-settings-prior.json"
private const val PRIOR_DESKTOP_LAUNCH_NAME = "desktop-launch"

// why: Splice's desktop-launch script is ~1 KB; reading 4 KiB checks the marker without loading arbitrary files.
private const val LAUNCH_MARKER_BYTES = 4_096
