// PORT-OF: UsageHud.kt (UsageStore) @ d8653a0 — invariants unchanged: the ring's disk lane (read
// on cold-start, atomically rewritten on flush), moved verbatim onto its own collaborator (HD-24,
// 2026-08-17). readEntriesFromDisk and persistSnapshot touch no ring state — that half is UsageRing.
package splice.head.usage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import splice.core.util.Cancellables
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

// MUST comfortably exceed MAX_RING_ENTRIES x ~50 bytes/row — at 2MB the reader treated a
// legitimately capped ring file (~2.25MB) as corrupt and DROPPED the whole live window on
// restart (audit 2026-07-18). 8MB keeps the corrupt-file guard with real headroom.
private const val MAX_USAGE_FILE_BYTES = 8L * 1024 * 1024

/** The usage ring's disk lane. Pure operations on [usageFile]; a mutation of ring state is
 *  [UsageRing]'s concern, not this file's. */
internal class UsageRingFile(
    private val usageFile: Path,
    private val writeLock: UsageWriteLock,
    private val log: LogSink,
    private val seedUsageFile: Path? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val usageJson = UsageJson()

    @Volatile
    internal var persistedVersion: Long = -1L
        private set

    // best-effort by design: a genuinely-absent or corrupt usage file reads as empty; cancellation
    // propagates. The file is a JSON array rewritten on every append (not JSONL). Growth is bounded
    // by the 5h window filter + MAX_RING_ENTRIES; oversize files are treated as empty. USG-005: the
    // drop still degrades to empty (never throws), but is logged via the same sink every other
    // component defaults to (DaemonLog::write) — the user's real 5h spend disappearing from the HUD
    // must leave a trace. DR-58: only PROVEN absence — NoSuchFileException with no path entry under
    // NOFOLLOW — is that quiet empty; there is no Files.exists pre-gate, because it FOLLOWED a usage
    // symlink to an unreadable target, read false, and returned empty SILENTLY — skipping the very
    // log this contract promises. A present-but-inaccessible file now flows to the read, throws
    // AccessDenied, and is logged like any other unreadable file; a DANGLING symlink (NoSuch, but
    // the entry exists) logs too. (This read is cold-start only — loaded once when UsageRing is created —
    // so the line cannot firehose; the per-event WRITE side keeps its streak latch below.)
    // When [usageFile] is genuinely absent or holds an empty 0.6.4 shutdown array on an upgraded provider
    // whose legacy head owns the shared pool, [seedUsageFile] carries the pre-upgrade 5h ring read-only
    // without mutating the legacy file. Unreadable/corrupt/oversize files stay logged and empty.
    internal fun readEntriesFromDisk(): List<UsageBucket> = when (val primary = readEntries(usageFile)) {
        is DiskRead.Loaded -> primary.entries.ifEmpty { seedEntries() }
        DiskRead.Absent -> seedEntries()
        DiskRead.Failed -> emptyList()
    }

    private fun seedEntries(): List<UsageBucket> =
        (seedUsageFile?.let(::readEntries) as? DiskRead.Loaded)?.entries.orEmpty()

    private fun readEntries(file: Path): DiskRead = Cancellables.runCatchingCancellable {
        val size = Files.size(file)
        if (size > MAX_USAGE_FILE_BYTES) {
            log(
                "[usage] $file is ${size}B > ${MAX_USAGE_FILE_BYTES}B cap; " +
                    "treating as empty, 5h window reset\n",
            )
            DiskRead.Failed
        } else {
            val entries = json.parseToJsonElement(Files.readString(file)).jsonArray.mapNotNull { row ->
                (row as? JsonObject)?.let(::decodeBucket)
            }
            DiskRead.Loaded(entries)
        }
    }.getOrElse {
        val genuinelyAbsent = it is java.nio.file.NoSuchFileException &&
            !Files.exists(file, LinkOption.NOFOLLOW_LINKS)
        if (genuinelyAbsent) {
            DiskRead.Absent
        } else {
            log(
                "[usage] $file unreadable/corrupt (${SafeFailureText.render(it)}); " +
                    "treating as empty, 5h window reset\n",
            )
            DiskRead.Failed
        }
    }

    private fun decodeBucket(row: JsonObject): UsageBucket = UsageBucket(
        timestampMs = usageJson.num(row["timestamp"]) ?: 0L,
        outputTokens = usageJson.num(row[OUTPUT_TOKENS]) ?: 0L,
    )

    private sealed class DiskRead {
        data class Loaded(val entries: List<UsageBucket>) : DiskRead()
        data object Absent : DiskRead()
        data object Failed : DiskRead()
    }

    // The read side logs both its degradations above; the write side was the silent half (DR-41c):
    // a failing persist dropped every snapshot with no trace, so the 5h window silently became
    // memory-only until restart forgot it. One line per failure STREAK, not per attempt — persist
    // runs per usage event and a full disk must not firehose the log.
    private var persistFailureLogged = false

    internal fun persistSnapshot(snapshot: List<UsageBucket>, version: Long) {
        synchronized(writeLock) {
            if (version <= persistedVersion) return
            val encoded = JsonWire.string(
                buildJsonArray {
                    snapshot.forEach { bucket ->
                        addJsonObject {
                            put("timestamp", bucket.timestampMs)
                            put(OUTPUT_TOKENS, bucket.outputTokens)
                        }
                    }
                },
            ) + "\n"
            val failure = Cancellables
                .runCatchingCancellable { SecureFile.writeAtomic0600(usageFile, encoded) }
                .exceptionOrNull()
            if (failure == null) {
                persistedVersion = version
                persistFailureLogged = false
            } else if (!persistFailureLogged) {
                persistFailureLogged = true
                // DR-139: through the sanitizer, like the read sink 27 lines up and like this
                // sink's exact twin, RateLimitStore's "[usage] ratelimit flush FAILED". DR-73
                // sealed the read half and left this one on raw `failure.message` — its sweep
                // counted FILES, not sinks. Nothing leaks today (every throwable SecureFile can
                // raise is a FileSystemException, which render allowlists), but the renderer
                // exists so that a future wrapped or custom exception cannot START quoting the
                // state bytes being written, and `.message` opts out of that silently.
                log(
                    "[usage] $usageFile persist FAILED (${SafeFailureText.render(failure)}); the 5h window " +
                        "survives in memory only until a later write succeeds\n",
                )
            }
        }
    }
}
