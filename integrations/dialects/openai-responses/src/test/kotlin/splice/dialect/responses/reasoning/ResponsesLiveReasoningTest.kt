// showReasoning, replayReasoning and summary are live: a head already running builds its next turn from the operator's
// current values.
package splice.dialect.responses.reasoning

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.LiveReasoning
import splice.dialect.responses.ReasoningSettings

class ResponsesLiveReasoningTest {

    private val body = AnthropicParse.parseAnthropicBody(
        """{"model":"m","messages":[{"role":"user","content":"hi"}]}""",
    )

    @Test
    fun `the next turn is built from the display and replay the operator has now`() = runTest {
        var now = ReasoningSettings(ReasoningDisplay.OFF, false, "low", "detailed")
        val started = ReasoningSettings(ReasoningDisplay.OFF, false, "high", "detailed", live = LiveReasoning { now })
        val provider = ReasoningProbeProvider(started)

        val hidden = provider.buildTurn(body, compact = false, sessionId = null)
        assertEquals(ReasoningDisplay.OFF, hidden.meta.reasoning.showReasoning)
        assertEquals(ReasoningDisplay.OFF, provider.showReasoning)

        now = ReasoningSettings(ReasoningDisplay.TEXT, true, "low", "concise")
        val shown = provider.buildTurn(body, compact = false, sessionId = null)
        assertEquals(ReasoningDisplay.TEXT, shown.meta.reasoning.showReasoning)
        assertEquals(ReasoningDisplay.TEXT, provider.showReasoning)
        assertTrue(provider.replayReasoning)
    }
}
