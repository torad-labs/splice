package splice.usage.sources.observability

import splice.core.perf.observation.PerfIssue
import splice.core.util.HandledFailures
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Prunes the recorder's files and folds minutes older than a day into hours, one hour a checkpoint.
 *
 * An hour whose minutes do not fit one hour file stays as minutes, and this process does not fold it again: the next
 * hour gets its turn. Until Nov 11, 2026 the oldest hour was tried first every time, so one that did not fit was
 * read again at every checkpoint, twice every five seconds and 66,183 times on one machine, and no later hour was ever
 * folded: minutes filled the disk allowance and the recorder kept 38 hours where it is meant to keep 35 days.
 */
internal class PerfHistoryRetention(private val files: PerfHistoryFiles) {
    private val unfolded = ConcurrentHashMap.newKeySet<Long>()

    fun maintain(now: Long): List<PerfIssue> {
        val issues = ArrayList<PerfIssue>()
        val entries = prune(now, issues)
        val cutoff = PerfHistoryFormat.hour(now - PERF_DAY_MS)
        val old = entries.filter { it.resolutionMs == PERF_MINUTE_MS && it.fromMs < cutoff }
        // One bounded hour per checkpoint; reads also roll older minutes up without mutating files.
        val hours = old.groupBy { PerfHistoryFormat.hour(it.fromMs) }
        unfolded.retainAll(hours.keys)
        hours.entries.firstOrNull { it.key !in unfolded }?.let { (hour, minutes) ->
            compact(hour, minutes, issues)
            // Compaction may publish or remove files even when it reports a deferred failure.
            prune(now, issues)
        }
        return issues.groupBy { it.code }.map { (code, values) -> PerfIssue(code, HISTORY_SINK, values.size.toLong()) }
    }

    private fun compact(hour: Long, minutes: List<PerfHistoryEntry>, issues: MutableList<PerfIssue>) {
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
            issues += PerfIssue("hour_compaction_deferred", HISTORY_SINK)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_history_retention.compact_malformed", failure)
            unfolded += hour
            issues += PerfIssue("hour_compaction_malformed", HISTORY_SINK)
        }
    }

    fun reserve(now: Long): List<PerfIssue> = ArrayList<PerfIssue>().also { prune(now, it) }

    private fun prune(now: Long, issues: MutableList<PerfIssue>): List<PerfHistoryEntry> {
        val entries = files.inventory()
        var held = entries.sumOf { it.bytes }
        val retained = ArrayList<PerfHistoryEntry>(entries.size)
        for (entry in entries) {
            val expired = entry.fromMs + entry.resolutionMs <= now - RETENTION_MS
            if (expired || held + PERF_HISTORY_FILE_BYTES + HISTORY_METADATA_RESERVE > PERF_HISTORY_DISK_BYTES) {
                files.remove(entry)
                held -= entry.bytes
                issues += PerfIssue(if (expired) "retention_expired" else "disk_evicted", HISTORY_SINK)
            } else {
                retained += entry
            }
        }
        return retained
    }
}

private const val RETENTION_MS = 35L * PERF_DAY_MS

// Leave 128 KiB of disk headroom for checkpoints and directory metadata before retaining another aggregate file.
private const val HISTORY_METADATA_RESERVE = 128L * 1_024
