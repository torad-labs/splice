package splice.head.wire.direct

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import splice.core.failure.HeadVoice
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.UsageSizing
import splice.head.wire.TurnWiring
import java.io.StringWriter

class DirectAnthropicTurnCancellationTest {
    private val turn = DirectAnthropicTurn(
        catalog = ModelCatalog(
            discoveryPrefix = "antigravity--",
            models = listOf(ModelEntry("gem-4-neon", "Gemini 4 Neon", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
        ),
        voice = HeadVoice("antigravity", loginCommand = "agy acp --login"),
    )

    private val usagePayload = TurnWiring().usagePayloadBuilder("gem-4-neon", UsageSizing())

    @Test
    fun `streaming turn rethrows CancellationException instead of swallowing it as IllegalStateException`() {
        val out = StringWriter()
        val caught = assertThrows<CancellationException> {
            runBlocking {
                turn.writeStream(out, "gem-4-neon", usagePayload) { sink ->
                    val idx = sink.openText()
                    sink.textDelta(idx, "partial")
                    throw CancellationException("client disconnected")
                }
            }
        }

        assertEquals("client disconnected", caught.message)
        assertTrue("partial" in out.toString(), out.toString())
        assertFalse("message_stop" in out.toString(), "cancelled stream must not emit message_stop: $out")
    }

    @Test
    fun `streaming turn still abandons cleanly on non-cancellation IllegalStateException`() = runBlocking {
        val out = StringWriter()

        turn.writeStream(out, "gem-4-neon", usagePayload) { sink ->
            val idx = sink.openText()
            sink.textDelta(idx, "partial")
            error("channel already closed")
        }

        assertTrue("partial" in out.toString(), out.toString())
        assertFalse("message_stop" in out.toString(), "abandoned stream must not emit message_stop: $out")
    }
}
