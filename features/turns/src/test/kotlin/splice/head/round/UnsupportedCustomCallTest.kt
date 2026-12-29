package splice.head.round

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.failure.ClientWire
import splice.core.turn.ErrorType
import splice.core.turn.GatewayCustomCall
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.upstream.RoundResult

class UnsupportedCustomCallTest {
    @Test
    fun `unarmed custom call fails honestly without erasing vendor usage`() = runTest {
        val billed = Usage(80, 7, 20, 3)
        val finishes = mutableListOf<TurnOutcome>()
        RoundStrategy(
            emitter = QuietSink(),
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "test",
                log = {},
                signals = RunnerSignals(),
                finish = { finishes += it },
            ),
            postRoundToSink = { _, _ -> error("single round must not buffer") },
            postRound = {
                RoundResult.Outcome(
                    TurnOutcome.Success(
                        hasToolUse = false,
                        incomplete = false,
                        usage = billed,
                        handoffs = RoundHandoffs(
                            customCalls = listOf(GatewayCustomCall("custom-1", "unknown", "", JsonObject(emptyMap()))),
                        ),
                    ),
                )
            },
        ).run(JsonObject(emptyMap()), fold = null, reanchor = null)
        assertEquals(1, finishes.size)
        val failure = finishes.single() as TurnOutcome.Failure
        assertEquals(ErrorType.INVALID_REQUEST, ClientWire.ownType(failure.cause))
        assertEquals(billed, failure.salvagedUsage)
    }
}
