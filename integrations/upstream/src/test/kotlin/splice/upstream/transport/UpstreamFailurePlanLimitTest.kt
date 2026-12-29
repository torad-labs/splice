// NEW: V4-419 at the transport. A failure caused by a spent PLAN window carries that window, so the turn's ending can
// record a plan-limit outcome and speak the reset: the ending is the only thing that crosses from the retry loop
// to the turn (RetryPolicy.giveUp returns it for each turn that meets the 429; since Oct 26 no turn is held behind
// another's, so every turn meets its own). Before this the window was dropped into the body text and the turn ended
// error:upstream-failed, "wait a moment and retry", for a plan spent until a day six days out (f7f1e9308;
// daemon.log:39520). A bare 429 gets bounded retries without inventing a plan window.
package splice.upstream.transport

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.usage.PlanLimit
import splice.upstream.failure.FailedReply
import splice.upstream.failure.ProviderDeviation
import splice.upstream.failure.Replies
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val MS = 1_000L

private const val BURST_BODY = """{"error":{"type":"rate_limit_exceeded","message":"slow down"}}"""

class UpstreamFailurePlanLimitTest {
    /** A body-reading provider's reader, as codex's is (CodexReplies): a usage_limit_reached body with a reset ahead
     *  names a 7-day window. */
    private val bodyReader = Replies(
        OpenAiReplies,
        object : ProviderDeviation {
            override fun planLimit(reply: FailedReply): PlanLimit? = weeklyLimitIn(reply)
        },
    )

    private fun ctx(replies: Replies) = PostContext(
        url = "https://api.example.test/v1/responses",
        auth = bodyReaderAuth,
        extraHeaders = { emptyMap() },
        replies = replies,
        recovery = PostRecovery(clientFrameEmitted = { false }),
        observers = PostObservers(onRetry = { }),
    )

    private fun secondsNow(): Long = System.currentTimeMillis() / MS

    @Test
    fun `the turn that meets a 429 naming a spent window carries that window`() = runTest {
        val reset = secondsNow() + SIX_DAYS_S
        val engine = MockEngine { respond(liveBody(reset), HttpStatusCode.TooManyRequests, headersOf()) }

        val failure = assertEnds<UpstreamFailed> {
            planLimitClient(engine).posted(ctx(bodyReader), "{}") { error("unreachable") }
        }

        assertEquals(429, failure.evidence.status)
        assertEquals(PlanLimit("seven_day", reset), failure.planLimit)
    }

    @Test
    fun `an unstated 429 ends after bounded retries and carries no invented window`() = runTest {
        val engine = MockEngine {
            respond(BURST_BODY, HttpStatusCode.TooManyRequests, headersOf())
        }

        val failure = assertEnds<UpstreamFailed> {
            planLimitClient(engine).posted(ctx(bodyReader), "{}") { error("unreachable") }
        }

        assertEquals(429, failure.evidence.status)
        assertNull(failure.planLimit)
    }
}
