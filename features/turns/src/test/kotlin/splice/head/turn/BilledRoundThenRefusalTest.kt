// NEW: Dec 25, 2026. A turn whose provider answered one round and refused the next ends with no outcome to stamp, and
// the first round's tokens, billed all the same, never reached the five-hour usage the status line reads.
package splice.head.turn

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ReasoningSettings
import splice.head.TestResponsesProvider
import splice.head.scripted.ClientRequest
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.head.usage.UsageStore
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.RoundInterceptor
import java.nio.file.Path

private const val BAD_REQUEST = 400

/** What each scripted whole answer bills in output. */
private const val ROUND_OUTPUT_TOKENS = 5L

/** [base], asking it a second time in the same turn, as code mode does once a script it ran is answered. */
private class TwoRounds(private val base: Provider) : Provider by base {
    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(
            roundInterceptor = RoundInterceptor { bodyJson, _, postRound ->
                val _ = postRound(bodyJson)
                postRound(bodyJson)
            },
        )
}

class BilledRoundThenRefusalTest {
    @Test
    fun `the tokens of an answered round are counted once when the provider refuses the round after it`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply { responsesAnswer("Running the numbers.") },
                reply {
                    status(BAD_REQUEST)
                    openAiErrorBody("invalid_request_error", "The request is malformed.", "invalid_request")
                },
            )
            val reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed")
            val head = custom("refused-second") { tuning, log ->
                TwoRounds(TestResponsesProvider(tuning, reasoning, log = log))
            }

            val answer = head.client.send(ClientRequest())

            assertNotNull(answer.error, answer.describe())
            assertEquals(2, provider.requests.size, "the refused round is not sent again")
        }

        // The stopped head's usage file, as the next daemon reads it.
        val kept = UsageStore(
            tmp.resolve("usage-scripted-refused-second-1.json"),
            tmp.resolve("ratelimit-scripted-refused-second-1.json"),
        )
        assertEquals(ROUND_OUTPUT_TOKENS, kept.readState().outputTokens5h)
    }
}
