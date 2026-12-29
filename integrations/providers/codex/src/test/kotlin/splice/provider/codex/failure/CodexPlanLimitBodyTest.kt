package splice.provider.codex.failure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.failure.LoginOwner
import splice.core.usage.PlanLimit
import splice.upstream.failure.FailedReply
import splice.upstream.failure.SentKey
import java.time.Instant

private const val NOW_S = 1_790_584_000L
private const val SIX_DAYS_S = 6L * 24 * 3_600

/** ChatGPT names a spent plan window in the 429 BODY. Its reader (CodexReplies, since failure-handling slice 3; the
 *  login provider until then) reads it into the same [PlanLimit] the transport already holds a turn on; a burst 429 and
 *  any other body read null. */
class CodexPlanLimitBodyTest {
    private fun planLimit(body: String): PlanLimit? = CodexReplies.planLimit(
        FailedReply(429, emptyMap(), body, LoginOwner.SPLICE, SentKey { _, _ -> false }, Instant.ofEpochSecond(NOW_S)),
    )

    private fun body(vararg fields: String) =
        """{"error":{"type":"usage_limit_reached","plan_type":"pro",${fields.joinToString(",")}}}"""

    @Test
    fun `a reset further out than one whole window is bounded by that window`() {
        val text = body("\"resets_at\":${NOW_S + 40 * 24 * 3_600L}", "\"limit_window_minutes\":10080")

        assertEquals(NOW_S + SIX_DAYS_S + 24 * 3_600L, planLimit(text)?.resetEpochSeconds)

        val endless = body("\"resets_at\":${Long.MAX_VALUE}", "\"limit_window_minutes\":10080")
        assertEquals(NOW_S + SIX_DAYS_S + 24 * 3_600L, planLimit(endless)?.resetEpochSeconds)
        val endlessWindow = body("\"resets_at\":${NOW_S + 100}", "\"limit_window_minutes\":${Long.MAX_VALUE}")
        assertEquals(NOW_S + 100, planLimit(endlessWindow)?.resetEpochSeconds, "a window of any length bounds nothing")
    }

    @Test
    fun `bodies that name no spent window read null and keep the burst schedule`() {
        val passed = body("\"resets_at\":${NOW_S - 10}", "\"limit_window_minutes\":10080")
        val burst = """{"error":{"type":"rate_limit_exceeded","message":"slow down","resets_at":${NOW_S + 60}}}"""
        val noReset = body("\"limit_window_minutes\":10080")

        assertNull(planLimit(passed), "a reset already passed names nothing")
        assertNull(planLimit(burst), "another error type is not a spent plan")
        assertNull(planLimit(noReset), "no reset, no hold")
        assertNull(planLimit("upstream connect error"), "not JSON at all")
        for (field in listOf("resets_at", "resets_in_seconds")) {
            assertNull(planLimit(body("\"$field\":${Long.MAX_VALUE}")), "$field names no instant there is")
        }
    }
}
