package splice.head.perf

import splice.core.model.TurnBill
import splice.core.perf.OutcomeTag
import splice.core.perf.OutcomeTags
import splice.core.perf.PerfKeys
import splice.core.turn.GymOutcome
import splice.core.turn.GymRequestObservation
import splice.core.turn.ObservedUsage

internal object GymTurnEnd {
    private val empty = setOf(OutcomeTag.EMPTY_MESSAGE.wire, OutcomeTag.EMPTY_MODEL.wire, OutcomeTag.EMPTY_COMPACT.wire)

    fun complete(request: GymRequestObservation, tag: String, counts: Map<String, Long>) {
        val outcome = when {
            tag == OutcomeTag.OK.wire -> GymOutcome.OK
            tag in empty -> GymOutcome.EMPTY
            OutcomeTags.isStopped(tag) || tag == OutcomeTag.CANCELLED.wire -> GymOutcome.STOPPED
            else -> GymOutcome.ERROR
        }
        request.completed(outcome, usage(counts))
    }

    /** The stamp covers all contributing rounds; TurnBill already includes absorbed output exactly once. */
    private fun usage(row: Map<String, Long>): ObservedUsage? {
        val required = listOf(
            PerfKeys.USAGE_OBSERVED_INPUT,
            PerfKeys.USAGE_OBSERVED_OUTPUT,
            PerfKeys.USAGE_OBSERVED_CACHE_READ,
        )
        if (!TurnBill.fullyReported(row) || required.any { row[it] != 1L }) return null
        val bill = TurnBill.total(row)
        // A clamped bucket is a billing fallback, not a measurement.
        val inclusive = (row[PerfKeys.IN_TOKENS] ?: 0L) + (row[PerfKeys.ABSORBED_IN_TOKENS] ?: 0L)
        if (bill.requestInput != inclusive || bill.output != row[PerfKeys.OUT_TOKENS]) return null
        return ObservedUsage(bill.requestInput, bill.output, bill.cacheRead, bill.cacheWrite)
    }
}
