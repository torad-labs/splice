package splice.launch.recipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import splice.client.desktop.LegacyDoorOverlay
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

internal const val DOOR_SETTINGS_DIR: String = "door-settings"

private const val SETTINGS_FILE_PREFIX = "merged-"
private const val LEGACY_FILE_PREFIX = "launch-"
private const val CALLER_FILE_PREFIX = "caller-"
private const val RELAUNCH_FILE_PREFIX = "relaunch-"
private const val SETTINGS_FILE_SUFFIX = ".json"

// why: fallback UUID-named merged and relaunch settings files (when no launcher pid is bound) expire after one day.
private const val STALE_SETTINGS_HOURS = 24L

/** Writes merged door `--settings` payloads to owner-only 0600 files so caller settings never enter process argv,
 *  and keeps a companion caller-only copy so live session relaunches preserve caller settings cleanly. */
internal class DoorSettingsFiles(private val dir: Path) {
    fun write(launchId: String?, json: String, callerJson: String): Path {
        ensureDir()
        sweep()
        val stem = launchId?.takeIf(::isPid) ?: UUID.randomUUID().toString()
        val file = dir.resolve("$SETTINGS_FILE_PREFIX$stem$SETTINGS_FILE_SUFFIX")
        writeFile(file, json)
        writeFile(dir.resolve("$CALLER_FILE_PREFIX$stem$SETTINGS_FILE_SUFFIX"), callerJson)
        return file
    }

    /** Null only for a path we did not generate. A recognized file must reach the next process intact. */
    fun handoffForRelaunch(mergedFile: Path): Path? {
        val file = mergedFile.normalize()
        val name = file.fileName.toString()
        if (file.parent != dir.toAbsolutePath().normalize() || !name.endsWith(SETTINGS_FILE_SUFFIX)) return null
        val source = when {
            name.startsWith(SETTINGS_FILE_PREFIX) ->
                dir.resolve(CALLER_FILE_PREFIX + name.removePrefix(SETTINGS_FILE_PREFIX))
            name.startsWith(LEGACY_FILE_PREFIX) -> file
            else -> return null
        }
        return Cancellables.runCatchingBestEffort {
            val settings = Json.parseToJsonElement(Files.readString(source)).jsonObject
            val caller = if (source == file) {
                LegacyDoorOverlay(StatePaths(dir.toAbsolutePath().parent).doorLoginDir).callerSettings(settings)
            } else {
                settings
            }
            ensureDir()
            val handoff = dir.resolve("$RELAUNCH_FILE_PREFIX${UUID.randomUUID()}$SETTINGS_FILE_SUFFIX")
            writeFile(handoff, caller.toString())
            handoff
        }.getOrElse { throw CallerSettingsUnavailable(it) }
    }

    private fun ensureDir() {
        SecureFile.ownerOnlyDirectory(dir)?.let { why ->
            throw IOException("door settings directory is not owner-only: $why")
        }
    }

    private fun writeFile(file: Path, json: String) {
        SecureFile.writeAtomic0600(file, json)
    }

    private fun sweep() {
        if (!Files.isDirectory(dir)) return
        val cutoff = Instant.now().minus(STALE_SETTINGS_HOURS, ChronoUnit.HOURS)
        val swept = Cancellables.runCatchingBestEffort {
            Files.newDirectoryStream(dir, "*$SETTINGS_FILE_SUFFIX").use { stream ->
                stream.forEach { file ->
                    if (isStale(file, cutoff)) Files.deleteIfExists(file)
                }
            }
        }
        HandledFailures.recordResult(swept, "door_settings_files.sweep")
    }

    private fun isStale(file: Path, cutoff: Instant): Boolean {
        val name = file.fileName.toString()
        val stem = when {
            name.startsWith(SETTINGS_FILE_PREFIX) -> name.removePrefix(SETTINGS_FILE_PREFIX)
            name.startsWith(CALLER_FILE_PREFIX) -> name.removePrefix(CALLER_FILE_PREFIX)
            name.startsWith(LEGACY_FILE_PREFIX) -> name.removePrefix(LEGACY_FILE_PREFIX)
            name.startsWith(RELAUNCH_FILE_PREFIX) -> null
            else -> return false
        }?.removeSuffix(SETTINGS_FILE_SUFFIX)
        val pid = stem?.takeIf(::isPid)?.toLongOrNull()
        return if (pid != null) {
            !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
        } else {
            Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)
        }
    }

    private fun isPid(text: String): Boolean = text.isNotEmpty() && text.all(Char::isDigit)
}

/** The cause may contain private settings, so only the fixed refusal is sent to the caller. */
public class CallerSettingsUnavailable(cause: Throwable) :
    IOException("could not hand off caller settings", cause)
