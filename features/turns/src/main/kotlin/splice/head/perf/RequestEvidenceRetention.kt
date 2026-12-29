package splice.head.perf

import kotlinx.serialization.Serializable

/** Expiry is dated by segment write time. It never proves event-time completeness for late usage. */
@Serializable
public data class RequestEvidenceRetention(
    val expiredSegments: Long = 0,
    val expiredBeforeWriteMs: Long? = null,
    val failedMaintenance: Long = 0,
    /** Rejected or pending work cannot be recovered after process loss from these files alone. */
    val lossAccountingComplete: Boolean = false,
)

/** Only these files belong to the new evidence store; legacy perf logs and full traces are separate. */
public object RequestEvidenceFormat {
    public const val RETENTION_FILE: String = "retention.json"
    private val head = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")

    // A name whose time no Long can hold is no segment's: eighteen digits always fit one.
    private val segment = Regex(
        "evidence-(${head.pattern})-([0-9]{1,18})-" +
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.jsonl",
    )

    /**
     * Every event in a segment last written at [writtenMs] is earlier than this. A file system dates a write by a
     * coarser clock than the one that stamps events, so a second is added.
     */
    public fun eventsBefore(writtenMs: Long): Long = writtenMs + WRITE_TIME_RESOLUTION_MS

    /** Whether [name] can be a head's name in a segment's file name. */
    internal fun isHead(name: String): Boolean = head.matches(name)

    public fun isSegment(name: String): Boolean = segment.matches(name)

    /** The writer puts exactly one head into a segment. Never infer a head from an unrecognised filename. */
    public fun headOf(name: String): String? = segment.matchEntire(name)?.groupValues?.get(1)

    /** When the writer started the segment, or null for a file it did not name. */
    public fun createdMs(name: String): Long? = segment.matchEntire(name)?.groupValues?.get(2)?.toLong()
}

// why: one second is the coarsest write time of the file systems splice runs on, so no event can be dated past it.
private const val WRITE_TIME_RESOLUTION_MS = 1_000L
