package splice.usage.sources.observability

import splice.core.util.HandledFailures
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Prunes the recorder's files and folds minutes older than a day into hours, one hour a checkpoint.
 *
 * An hour whose minutes do not fit one hour file stays as minutes, and this process does not fold it again: the next
 * hour gets its turn. A read answers for such an hour from its minutes, so it is no coverage issue. Until Nov 11, 2026
 * the oldest hour was tried first every time, so one that did not fit was read again at every checkpoint, twice every
 * five seconds and 66,183 times on one machine, and no later hour was ever folded: minutes filled the disk allowance
 * and the recorder kept 38 hours where it is meant to keep 35 days.
 */
internal class PerfHistoryRetention(private val files: PerfHistoryFiles, private val issues: PerfHistoryIssues) {
    private val unfolded = ConcurrentHashMap.newKeySet<Long>()

    fun maintain(now: Long) {
        issues.expire(now - PERF_HISTORY_RETENTION_MS)
        val entries = prune(now)
        val cutoff = PerfHistoryFormat.hour(now - PERF_DAY_MS)
        val old = entries.filter { it.resolutionMs == PERF_MINUTE_MS && it.fromMs < cutoff }
        // One bounded hour per checkpoint; reads also roll older minutes up without mutating files.
        val hours = old.groupBy { PerfHistoryFormat.hour(it.fromMs) }
        unfolded.retainAll(hours.keys)
        hours.entries.firstOrNull { it.key !in unfolded }?.let { (hour, minutes) ->
            compact(hour, minutes)
            // Compaction may publish or remove files even when it reports a deferred failure.
            prune(now)
        }
    }

    private fun compact(hour: Long, minutes: List<PerfHistoryEntry>) {
        try {
            if (files.existing(hour, PERF_HOUR_MS) == null) {
                val fold = PerfHourFold(hour)
                minutes.forEach { fold.add(files.read(it)) }
                files.write(fold.result())
            }
            minutes.forEach(files::remove)
        } catch (failure: IOException) {
            HandledFailures.record("perf_history_retention.compact_io", failure)
            unfolded += hour
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_history_retention.compact_malformed", failure)
            unfolded += hour
        }
    }

    fun reserve(now: Long) { prune(now) }

    private fun prune(now: Long): List<PerfHistoryEntry> {
        val entries = files.inventory()
        var held = entries.sumOf { it.bytes }
        val retained = ArrayList<PerfHistoryEntry>(entries.size)
        for (entry in entries) {
            val until = entry.fromMs + entry.resolutionMs
            val expired = until <= now - PERF_HISTORY_RETENTION_MS
            if (expired || held + PERF_HISTORY_FILE_BYTES + HISTORY_METADATA_RESERVE > PERF_HISTORY_DISK_BYTES) {
                files.remove(entry)
                held -= entry.bytes
                // A read names what is past the retention itself; what the disk cap took is known only here.
                if (!expired) issues.add("disk_evicted", entry.fromMs, until)
            } else {
                retained += entry
            }
        }
        return retained
    }
}

// Leave 128 KiB of disk headroom for checkpoints and directory metadata before retaining another aggregate file.
private const val HISTORY_METADATA_RESERVE = 128L * 1_024
