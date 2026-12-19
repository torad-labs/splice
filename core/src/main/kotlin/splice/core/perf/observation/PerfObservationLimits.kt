package splice.core.perf.observation

/** Count and byte ceilings shared by the pure perf contracts and the observation aggregate. */
public object PerfObservationLimits {
    // why: Cap the complete dimension product per metric family, including its explicit overflow scope.
    public const val MAX_METRIC_SCOPES: Int = 256

    // why: Bound sparse minute/histogram state across all metric families before byte admission.
    public const val MAX_CELLS: Int = 2048

    // why: Bound process-lifetime series totals. Seven daemon runs from Dec 14 to 16, 2026 reached 485 to 752 distinct
    // series each; about twice the most keeps a long run whole in at most 2.25 MiB of observation memory.
    public const val MAX_TOTAL_SERIES: Int = 1536

    // why: Cap live request, attempt and tool bookkeeping independently of the shared byte budget.
    public const val MAX_HANDLES: Int = 1024

    // why: Keep duplicate-observation and terminal tombstones finite instead of retaining every lifetime identifier.
    public const val MAX_DEDUP: Int = 2048

    // why: Bound concurrently integrated gauge series so active resources cannot exhaust observation state.
    public const val MAX_GAUGES: Int = 512

    // why: Bound retained dimension/provenance strings before estimating their UTF-16 storage.
    public const val MAX_LABEL: Int = 128

    // why: Keep two hours of live minute aggregates; longer retention belongs to persisted history.
    public const val RETAINED_MINUTES: Int = 120

    // why: All cumulative aggregate replacements align to one-minute wall windows.
    public const val AGGREGATE_MINUTE_MS: Long = 60000L

    // why: The schema advertises a five-second gauge sampling cadence within those minute windows.
    public const val GAUGE_SAMPLE_INTERVAL_MS: Long = 5000L

    // why: Reserve 16 MiB for observation state within the plan's 32 MiB combined observation/work allowance.
    public const val OBSERVATION_MEMORY_LIMIT_BYTES: Long = 16L * 1024 * 1024

    // why: Leave explicit headroom for estimates that cannot account for every JVM/container allocation.
    public const val HEADROOM_BYTES: Long = 2L * 1024 * 1024

    // why: One admitted snapshot temporarily copies the aggregate map and creates its immutable result together.
    public const val OBSERVATION_SNAPSHOT_BYTES: Long = 4L * 1024 * 1024
    public const val ALLOCATABLE_BYTES: Long =
        OBSERVATION_MEMORY_LIMIT_BYTES - HEADROOM_BYTES - OBSERVATION_SNAPSHOT_BYTES

    // why: Charge histogram buckets, aggregate values and map entries conservatively without measuring JVM allocation.
    public const val AGGREGATE_CELL_BYTES: Long = 1536L

    // why: Reserve bounded dimension strings and set/map overhead for each retained family scope.
    public const val OBSERVATION_SCOPE_BYTES: Long = 1024L

    // why: Charge each bounded observation/terminal identifier and its deduplication entry.
    public const val ID_BYTES: Long = 512L

    // why: Reserve the series key, current value and integration state for each active gauge.
    public const val GAUGE_BYTES: Long = 1024L

    // why: Charge a live request/attempt/tool handle until it becomes bounded terminal tombstone state.
    public const val HANDLE_BYTES: Long = 1024L
}
