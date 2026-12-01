package splice.core.failure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.ErrorType
import splice.core.util.LocalTimeText
import splice.core.wire.HttpStatus
import java.time.Instant
import java.time.ZoneId

class PaymentAndMovesWordingTest {
    private val now = Instant.parse("2026-12-01T18:00:00Z")
    private val lines = SpliceLines(LocalTimeText(ZoneId.of("UTC")))
    private val beforeCommit = Position(Moment.BEFORE_COMMIT, streamBegan = false)

    private fun facts(
        head: String = "anthropic",
        providerName: String? = "Anthropic",
        repeated: Boolean = false,
        otherLogin: Boolean = false,
    ): LineFacts = LineFacts(
        head = head,
        loginCommand = null,
        providerName = providerName,
        local = false,
        request = RequestFacts(compaction = false, firstExchange = false, repeated = repeated, otherLogin = otherLogin),
        now = now,
    )

    @Test
    fun `raw NeedsPayment classifies as permanent Family P and never promises a resend`() {
        val creditCause = FailureCause.Provider.NeedsPayment(
            Lift.Unstated,
            subscription = false,
            said = ProviderWordsFilter.of("Insufficient balance"),
        )
        val subscriptionCause = FailureCause.Provider.NeedsPayment(Lift.Unstated, subscription = true)
        val nonStream = Position(Moment.NON_STREAM, streamBegan = false)

        for (cause in listOf(creditCause, subscriptionCause)) {
            for (at in listOf(beforeCommit, nonStream)) {
                val answer = ClientWire.answer(cause, at)
                assertEquals(HttpStatus.BAD_REQUEST, answer.status, "$cause at $at")
                assertEquals(ErrorType.INVALID_REQUEST, answer.type, "$cause at $at")
                assertEquals(false, answer.shouldRetry, "$cause at $at")
                assertFalse(answer.clientResends, "$cause at $at must not ask Claude Code to resend")
            }
        }

        val creditAnswer = ClientWire.answer(creditCause, beforeCommit)
        val creditText = lines.ending(creditCause, beforeCommit, creditAnswer, facts("claude-kimi", "Kimi")).text
        assertTrue("claude-kimi's Kimi account cannot pay for this turn" in creditText, creditText)
        assertTrue("Add credit with Kimi, then send the message again." in creditText, creditText)
        assertFalse("Claude Code sends this turn again." in creditText, creditText)

        val subAnswer = ClientWire.answer(subscriptionCause, beforeCommit)
        val subText = lines.ending(subscriptionCause, beforeCommit, subAnswer, facts("claude-kimi", "Kimi")).text
        assertTrue("claude-kimi's Kimi subscription is not active" in subText, subText)
        assertTrue("Renew it with Kimi, then send the message again." in subText, subText)
        assertFalse("Claude Code sends this turn again." in subText, subText)
    }

    @Test
    fun `weekly-limit Outlast MOVES keeps continuation wording on normal fallback and drops it on stopsForGood`() {
        val limited = FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.WEEKLY)
        val cause = FailureCause.Splice.HoldOutlasted(Outlast.MOVES, limited, nextReset = null)

        val normalAnswer = ClientWire.answer(cause, beforeCommit, repeated = false)
        assertTrue(normalAnswer.clientResends, "normal Outlast.MOVES asks Claude Code to resend")
        val normalText = lines
            .ending(cause, beforeCommit, normalAnswer, facts(repeated = false, otherLogin = true))
            .text
        assertEquals(
            "[splice] Every anthropic login reached its weekly limit, so this turn goes on under a model that has " +
                "room. Claude Code sends this turn again.",
            normalText,
        )

        val stoppedAnswer = ClientWire.answer(cause, beforeCommit, repeated = true)
        assertFalse(stoppedAnswer.clientResends, "repeated Outlast.MOVES stops for good")
        val stoppedText = lines.ending(cause, beforeCommit, stoppedAnswer, facts(repeated = true, otherLogin = true))
            .text
        assertEquals(
            "[splice] Every anthropic login reached its weekly limit after Claude Code sent this turn again, so this " +
                "turn stopped. Send the message again later.",
            stoppedText,
        )
        assertFalse("goes on under a model that has room" in stoppedText, stoppedText)
    }

    @Test
    fun `unwindowed Outlast MOVES reads cleanly on both normal fallback and stopsForGood`() {
        val limited = FailureCause.Provider.Limited(Lift.Unstated, window = null)
        val cause = FailureCause.Splice.HoldOutlasted(Outlast.MOVES, limited, nextReset = null)

        val normalAnswer = ClientWire.answer(cause, beforeCommit, repeated = false)
        val normalText = lines
            .ending(cause, beforeCommit, normalAnswer, facts(repeated = false, otherLogin = true))
            .text
        assertEquals(
            "[splice] No anthropic login can serve this model, so this turn goes on under a model that has room. " +
                "Claude Code sends this turn again.",
            normalText,
        )

        val stoppedAnswer = ClientWire.answer(cause, beforeCommit, repeated = true)
        val stoppedText = lines.ending(cause, beforeCommit, stoppedAnswer, facts(repeated = true, otherLogin = true))
            .text
        assertEquals(
            "[splice] No anthropic login can serve this model after Claude Code sent this turn again, so this turn " +
                "stopped. Send the message again later.",
            stoppedText,
        )
    }
}
