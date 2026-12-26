package splice.head.perf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.turn.ObservedUsage
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnTransport

class TurnLifecycleEndTest {
    @Test
    fun `only client abandonment and an operator stop are stopped, not a watchdog cutoff`() {
        val cases = mapOf(
            OutcomeTag.OK.wire to TurnLifecycleOutcome.OK,
            OutcomeTag.EMPTY_MESSAGE.wire to TurnLifecycleOutcome.EMPTY,
            OutcomeTag.EMPTY_MODEL.wire to TurnLifecycleOutcome.EMPTY,
            OutcomeTag.EMPTY_COMPACT.wire to TurnLifecycleOutcome.EMPTY,
            OutcomeTag.CLIENT_ABORT.wire to TurnLifecycleOutcome.STOPPED,
            "error:stopped" to TurnLifecycleOutcome.STOPPED,
            OutcomeTag.CANCELLED.wire to TurnLifecycleOutcome.ERROR,
            OutcomeTag.TURN_CAP.wire to TurnLifecycleOutcome.ERROR,
            OutcomeTag.UPSTREAM_FAILED.wire to TurnLifecycleOutcome.ERROR,
        )
        cases.forEach { (tag, expected) -> assertEquals(expected, complete(tag).first, tag) }
    }

    private val measured = mapOf(
        PerfKeys.IN_TOKENS to 8L,
        PerfKeys.OUT_TOKENS to 5L,
        PerfKeys.CACHED_TOKENS to 0L,
        PerfKeys.CACHE_WRITE_TOKENS to 0L,
        PerfKeys.USAGE_OBSERVED_INPUT to 1L,
        PerfKeys.USAGE_OBSERVED_OUTPUT to 1L,
        PerfKeys.USAGE_OBSERVED_CACHE_READ to 1L,
    )

    @Test
    fun `a measured zero is known and absorbed output is already in the turn total`() {
        assertEquals(ObservedUsage(8, 5, 0, 0), complete(OutcomeTag.OK.wire, measured).second)
        val rounds = measured + mapOf(
            PerfKeys.ABSORBED_ROUNDS to 1L,
            PerfKeys.ABSORBED_IN_TOKENS to 6L,
            PerfKeys.ABSORBED_CACHED_TOKENS to 3L,
            PerfKeys.ABSORBED_CACHE_WRITE_TOKENS to 1L,
            PerfKeys.ABSORBED_OUT_TOKENS to 2L,
        )
        assertEquals(ObservedUsage(14, 5, 3, 1), complete(OutcomeTag.OK.wire, rounds).second)
    }

    @Test
    fun `unavailable partial clamped and cut-off bills stay unknown`() {
        assertNull(complete(OutcomeTag.OK.wire).second)
        measured.keys.forEach { key -> assertNull(complete(OutcomeTag.OK.wire, measured - key).second, key) }
        val clamped = measured + (PerfKeys.CACHED_TOKENS to 9L)
        assertNull(complete(OutcomeTag.OK.wire, clamped).second)
        val cut = measured + (PerfKeys.CUT_SOURCE_ROUNDS to 1L)
        assertNull(complete(OutcomeTag.OK.wire, cut).second)
    }

    private fun complete(
        tag: String,
        counts: Map<String, Long> = emptyMap(),
    ): Pair<TurnLifecycleOutcome, ObservedUsage?> {
        val request = object : TurnLifecycleObserver {
            lateinit var result: Pair<TurnLifecycleOutcome, ObservedUsage?>

            override fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long) = Unit

            override fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?) {
                result = outcome to usage
            }
        }
        TurnLifecycleEnd().complete(request, tag, counts)
        return request.result
    }
}
