// NEW: V4-456 — atomic duration and epoch-start observations on one turn's monotonic origin.
package splice.core.perf

internal val intervalStartKeys: Map<String, String> = mapOf(
    PerfKeys.UP_GAP_MAX_MS to PerfKeys.UP_GAP_MAX_START_EPOCH_MS,
    PerfKeys.OUT_HOLD_MAX_MS to PerfKeys.OUT_HOLD_MAX_START_EPOCH_MS,
    PerfKeys.UP_WIRE_GAP_MAX_MS to PerfKeys.UP_WIRE_GAP_MAX_START_EPOCH_MS,
    PerfKeys.UP_READ_WAIT_MAX_MS to PerfKeys.UP_READ_WAIT_MAX_START_EPOCH_MS,
    PerfKeys.UP_READ_IDLE_MAX_MS to PerfKeys.UP_READ_IDLE_MAX_START_EPOCH_MS,
)

/** The monitor a turn's perf counters and paired intervals publish under, so one observation lands atomically. */
internal class TurnPerfLock

/** Paired interval observations share their owner's lock and snapshot; no second clock is sampled. */
public class PerfIntervals internal constructor(
    private val owner: TurnPerf,
    private val epochOriginMs: Long,
) {
    /** Inputs use the owner's legacy elapsed origin. Ties keep the first interval and event kind. */
    public fun record(
        counter: String,
        fromMs: Long,
        toMs: Long,
        end: UpstreamGapEnd = UpstreamGapEnd.UNKNOWN,
        attempt: Long? = null,
    ) {
        owner.recordMax(
            counter = counter,
            value = toMs - fromMs,
            end = end,
            startEpochMs = epochOriginMs + fromMs,
            attempt = attempt,
        )
    }
}
