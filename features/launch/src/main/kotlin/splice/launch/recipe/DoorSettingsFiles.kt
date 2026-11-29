package splice.launch.recipe

import splice.core.util.Cancellables
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val SETTINGS_FILE_PREFIX = "launch-"
private const val SETTINGS_FILE_SUFFIX = ".json"

// why: fallback UUID-named merged settings files (when no launcher pid is sent) expire after one day.
private const val STALE_SETTINGS_HOURS = 24L

/** Writes merged door `--settings` payloads to owner-only 0600 files so caller settings never enter process argv. */
internal class DoorSettingsFiles(private val dir: Path) {
    fun write(launchId: String?, json: String): Path {
        SecureFile.ownerOnlyDirectory(dir)?.let { why ->
            throw IOException("door settings directory is not owner-only: $why")
        }
        sweep()
        val stem = launchId?.takeIf(::isPid) ?: UUID.randomUUID().toString()
        val file = dir.resolve("$SETTINGS_FILE_PREFIX$stem$SETTINGS_FILE_SUFFIX")
        SecureFile.writeAtomic0600(file, json)
        return file
    }

    private fun sweep() {
        if (!Files.isDirectory(dir)) return
        val cutoff = Instant.now().minus(STALE_SETTINGS_HOURS, ChronoUnit.HOURS)
        Cancellables.discard(
            Cancellables.runCatchingBestEffort {
                Files.newDirectoryStream(dir, "$SETTINGS_FILE_PREFIX*$SETTINGS_FILE_SUFFIX").use { stream ->
                    stream.forEach { file ->
                        if (isStale(file, cutoff)) Files.deleteIfExists(file)
                    }
                }
            },
            "stale door settings files are swept best-effort on the next launch",
        )
    }

    private fun isStale(file: Path, cutoff: Instant): Boolean {
        val stem = file.fileName.toString().removePrefix(SETTINGS_FILE_PREFIX).removeSuffix(SETTINGS_FILE_SUFFIX)
        if (isPid(stem)) {
            val pid = stem.toLongOrNull() ?: return false
            return !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
        }
        return Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)
    }

    private fun isPid(text: String): Boolean = text.isNotEmpty() && text.all(Char::isDigit)
}
