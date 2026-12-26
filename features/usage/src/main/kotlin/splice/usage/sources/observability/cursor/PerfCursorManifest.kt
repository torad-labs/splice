package splice.usage.sources.observability.cursor

import kotlinx.serialization.Serializable

// Expire cursor indexes after thirty minutes so abandoned traversals do not retain managed disk indefinitely.
internal const val PERF_CURSOR_TTL_MS: Long = 30L * 60 * 1_000

// Reserve at most 16 MiB of managed disk for cursor indexes and manifests, separate from evidence retention.
internal const val PERF_CURSOR_DISK_BYTES: Long = 16L * 1_024 * 1_024

// Each index entry stores one four-byte segment number and two eight-byte byte offsets.
internal const val PERF_CURSOR_ENTRY_BYTES: Int = 20

// Freeze at most 256 segment descriptors so cursor manifests have a bounded inventory.
internal const val PERF_CURSOR_MAX_SEGMENTS: Int = 256

// Reject records above 128 KiB before row decoding to bound one cursor step.
internal const val PERF_CURSOR_MAX_LINE_BYTES: Int = 128 * 1_024

// Stop after 512 MiB of cumulative scan work; this is an I/O-work budget, not a heap allocation.
internal const val PERF_CURSOR_WORK_BYTES: Long = 512L * 1_024 * 1_024

// Reserve 4 MiB of shared work memory for cursor construction and page decoding.
internal const val PERF_CURSOR_RESERVE_BYTES: Long = 4L * 1_024 * 1_024

// Bound retained cursor output to 2 MiB so a page cannot consume the full query-work reservation.
internal const val PERF_CURSOR_OUTPUT_BYTES: Long = 2L * 1_024 * 1_024

@Serializable
internal data class PerfCursorManifest(
    public val id: String,
    public val asOfMs: Long,
    public val fromMs: Long,
    public val untilMs: Long,
    public val filterHash: String,
    public val segments: List<PerfCursorSegment>,
    public val matching: Long,
    public val issues: List<String>,
    public val malformed: Long,
    public val scannedRows: Long,
    public val scannedBytes: Long,
    public val schemaVersion: Int = 1,
)

@Serializable
internal data class PerfCursorSegment(
    public val id: String,
    public val fileName: String,
    public val fileKey: String?,
    public val end: Long,
    public val digest: String,
)

internal data class PerfCursorPosition(public val segment: Int, public val start: Long, public val end: Long)
