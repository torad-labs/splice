// A direct turn that finished ends its stream, whatever its keepalive was doing at that moment. The keepalive shares
// one lock with the model's frames, so a tick that comes due while the last frame is written waits for that lock. The
// turn then ends and stops the keepalive, which is how every turn stops it. That stop is a CancellationException, on
// the JVM an IllegalStateException, and the keepalive reported it as a closed client: the whole answer was on the
// wire and the stream was cut before its ending.
package splice.head.wire.direct

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.HeadVoice
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.UsageSizing
import splice.head.wire.NATIVE_CLIENT_PING_MS
import splice.head.wire.TurnWiring
import splice.http.SseResponse
import java.io.FilterWriter
import java.io.Writer

private const val MODEL = "gem-4-neon"

/** The client's connection, on which the keepalive's tick comes due while the frame that closes the answer's block is
 *  being written. The turn holds the lock for the whole write, so the tick ends up waiting for it: no race decides. */
@OptIn(ExperimentalCoroutinesApi::class)
private class TickDuringLastFrame(out: Writer, private val time: TestCoroutineScheduler) : FilterWriter(out) {
    override fun write(str: String, off: Int, len: Int) {
        super.write(str, off, len)
        if ("event: content_block_stop" in str) time.advanceTimeBy(NATIVE_CLIENT_PING_MS + 1)
    }
}

class DirectKeepAliveAtTurnEndTest {
    private val turn = DirectAnthropicTurn(
        catalog = ModelCatalog(
            discoveryPrefix = "antigravity--",
            models = listOf(ModelEntry(MODEL, "Gemini 4 Neon", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
        ),
        voice = HeadVoice("antigravity", loginCommand = "agy acp --login"),
    )
    private val usagePayload = TurnWiring().usagePayloadBuilder(MODEL, UsageSizing())

    @Test
    fun `an answer that ends while a keepalive waits to write still gets its ending`() = testApplication {
        routing {
            get("/turn") {
                call.respond(
                    SseResponse { out ->
                        // The turn runs on virtual time, so the tick comes due exactly where the connection says.
                        runTest {
                            turn.writeStream(TickDuringLastFrame(out, testScheduler), MODEL, usagePayload) { sink ->
                                val index = sink.openText()
                                sink.textDelta(index, "ready")
                                sink.closeBlock(index)
                                DirectTurnOutcome()
                            }
                        }
                    },
                )
            }
        }

        val stream = client.get("/turn").bodyAsText()

        assertTrue("ready" in stream, "the answer is on the wire: $stream")
        assertTrue("event: message_stop" in stream, "and the client is told that it is whole: $stream")
    }
}
