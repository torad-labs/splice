// NEW: a perf row bills its final round and every round it absorbed, each priced once.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.perf.PerfKeys
import splice.core.speed.Speed
import splice.core.turn.AbsorbedRounds
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.turn.UsageHistory
import splice.core.turn.UsageOrigin

private const val TIER_OVER = 120_000L
private const val CENT_FRACTION = 1e-12

class TurnBillTest {
    private val cost = TokenCost()
    private val rates = ModelRates(
        input = 2.0,
        cacheRead = 0.2,
        output = 10.0,
        cacheWrite = 2.5,
        longContext = LongContextRates(overInputTokens = TIER_OVER, input = 4.0, cacheRead = 0.4, output = 15.0),
    )

    @Test
    fun `an unreported failure cannot stamp four measured zeros`() {
        val unreported = TurnOutcome.Failure(
            cause = FailureCause.Provider.Unrecognized(clientError = false),
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence("synthetic failure"),
        ).salvagedUsage
        assertTrue(TurnBill.counters(unreported).isEmpty())
    }

    @Test
    fun `a reported all-zero usage remains a measured zero-dollar bill`() {
        val row = TurnBill.counters(Usage())
        assertEquals(0L, row[PerfKeys.IN_TOKENS])
        assertEquals(0L, row[PerfKeys.OUT_TOKENS])
        assertEquals(0.0, priceOf(row))
    }

    @Test
    fun `a turn writes the absorbed counters only when it absorbed a round`() {
        val single = TurnBill.counters(Usage(inputTokens = 10, outputTokens = 2))
        assertTrue(single.keys.none { it.startsWith("absorbed_") }, "a one-round turn adds no keys: $single")

        val rounds =
            AbsorbedRounds(rounds = 2, inputTokens = 30, cachedTokens = 5, cacheWriteTokens = 1, outputTokens = 4)
        val usage = Usage(
            inputTokens = 20,
            outputTokens = 9,
            origin = UsageOrigin(history = UsageHistory(absorbed = rounds)),
        )
        val row = TurnBill.counters(usage)
        assertEquals(rounds, TurnBill.absorbed(row), "the row reads back what the turn wrote")
        assertEquals(9L, row[PerfKeys.OUT_TOKENS], "out_tokens stays the turn's whole output")
    }

    /** A cut round's tokens never arrived, so the row counts the round and bills nothing more for it. */
    @Test
    fun `a turn that cut a source round counts it beside its own buckets, and only then`() {
        val plain = Usage(inputTokens = 10, outputTokens = 2)
        assertTrue(PerfKeys.CUT_SOURCE_ROUNDS !in TurnBill.counters(plain), "${TurnBill.counters(plain)}")

        val row = TurnBill.counters(plain + Usage(origin = UsageOrigin(history = UsageHistory(cutRounds = 2))))
        assertEquals(2L, row[PerfKeys.CUT_SOURCE_ROUNDS], "$row")
        assertNull(TurnBill.usd(row, rates), "the cut source bill is unknown")
        assertEquals(priceOf(TurnBill.counters(plain)), TurnBill.lowerBoundUsd(row, rates)!!, CENT_FRACTION)
    }

    /** A Responses model reports its reasoning tokens inside its output-token details, so they are already in
     *  out_tokens: the row reports the part without ever billing it again, and a row that carries the counter
     *  costs what the same row without it costs. Absent, never zero, on a dialect that reports none. */
    @Test
    fun `a turn reports its reasoning tokens only when it had some, and pricing never counts them twice`() {
        val plain = Usage(inputTokens = 10_000, outputTokens = 2_000)
        assertTrue(PerfKeys.REASONING_TOKENS !in TurnBill.counters(plain), "${TurnBill.counters(plain)}")

        val row = TurnBill.counters(plain.copy(reasoningTokens = 1_800))
        assertEquals(1_800L, row[PerfKeys.REASONING_TOKENS], "$row")
        assertEquals(2_000L, row[PerfKeys.OUT_TOKENS], "the reported output still holds the whole output: $row")
        assertEquals(priceOf(TurnBill.counters(plain)), priceOf(row), CENT_FRACTION)
        assertEquals(TurnBill.total(TurnBill.counters(plain)), TurnBill.total(row), "$row")
    }

    @Test
    fun `each absorbed round is priced as a request of its own, at its own tier`() {
        val early = Usage(inputTokens = 100_000, outputTokens = 300, cachedTokens = 60_000)
        val final = Usage(inputTokens = 150_000, outputTokens = 500, cachedTokens = 90_000)
        val row = TurnBill.counters(
            final.copy(
                outputTokens = 800,
                origin = UsageOrigin(history = UsageHistory(absorbed = early.finalRound)),
            ),
        )

        val separately = priceOf(TurnBill.counters(early)) + priceOf(TurnBill.counters(final))
        assertEquals(separately, priceOf(row), CENT_FRACTION)
        assertTrue(separately < cost.of(TurnBill.total(row), rates), "one summed request would price at the tier")

        // A threshold nothing reaches puts no request past it, so a fast turn keeps its speed's card.
        val unreachable = rates.copy(
            longContext = rates.longContext?.copy(overInputTokens = Long.MAX_VALUE),
            fast = SpeedRates(input = 4.0, cacheRead = 0.4, output = 20.0),
        )
        val two = TurnBill.counters(
            Usage(origin = UsageOrigin(history = UsageHistory(absorbed = AbsorbedRounds(2, 300_000, 0, 0, 0)))),
        )
        assertEquals(1.2, TurnBill.usd(two + (PerfKeys.SPEED to Speed.FAST.code), unreachable)!!, CENT_FRACTION)
    }

    private fun priceOf(row: Map<String, Long>): Double = requireNotNull(TurnBill.usd(row, rates))
}
