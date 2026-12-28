// NEW: failure-handling slice 0. The harness works when what a scripted provider does reaches the client through
// a real head of each API type, and when hours of waiting pass on the virtual clock in no real time. Every
// assertion reads what the client received, or what the provider was asked.
package splice.head.scripted

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ScriptedProviderTest {
    @Test
    fun `a scripted Anthropic error reaches the client through a passthrough head`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { status(529); anthropicErrorBody("overloaded_error", "Overloaded") })

            val answer = anthropic().client.send()

            assertEquals("overloaded_error", answer.error?.type, answer.describe())
            assertTrue(provider.requests.isNotEmpty(), "the head never asked the provider: ${answer.describe()}")
            assertTrue(
                provider.requests.all { it.transport == Transport.HTTP && it.path == "/v1/messages" },
                "the head asks over Anthropic Messages: ${provider.requests.map { it.path }}",
            )
        }
    }

    @Test
    fun `a scripted Chat stream cut mid-answer reaches the client as a cut`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            // Held before the cut, and released once the client holds the words, so the cut falls after them.
            provider.script(reply { chatText("partial words"); hold(); cut() })
            val stream = chat().client.open()

            stream.awaitText("partial words")
            provider.release()
            val answer = stream.finish()

            assertEquals("partial words", answer.text, "the words before the cut stay, once: ${answer.describe()}")
            assertFalse(answer.completed, "a cut answer never reads as finished: ${answer.describe()}")
            assertTrue(answer.error != null || answer.cut, "the answer ends on the cut: ${answer.describe()}")
        }
    }
}
