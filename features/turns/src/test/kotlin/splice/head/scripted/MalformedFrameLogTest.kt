// NEW: the log line for an upstream frame that is not JSON shows the frame without the value of a header it quotes.
package splice.head.scripted

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val TURN_STATE = "a-made-up-turn-state"

class MalformedFrameLogTest {
    @Test
    fun `a malformed frame that quotes a turn state is logged without it`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { event("""{"x-codex-turn-state":"$TURN_STATE", cut"""); chatAnswer("answered") })
            val head = chat()

            val answer = head.client.send()

            assertEquals("answered", answer.text, answer.describe())
            val line = head.log.single { "malformed SSE frame skipped" in it }
            assertFalse(TURN_STATE in line, line)
            assertTrue("x-codex-turn-state" in line, "the header's name stays: $line")
        }
    }
}
