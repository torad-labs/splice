// A provider that echoes the key a request carried does it inside its stream too: an error chunk, an error event, a
// response.failed over either transport, or an error object where a stream should be. The HTTP reading masked the key
// and these did not, so the person's line and the daemon's log both showed it (slop record f9:374). Each arm drives a
// real head whose login signs with ScriptedLogin.FIRST, a made-up token.
package splice.head.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ReplyScript
import splice.head.scripted.ScriptedHead
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.ScriptedLogin
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

/** What the provider says about the request, naming the key it came with. */
private const val ECHO = "Rejected credential ${ScriptedLogin.FIRST} for this workspace"

/** The part of [ECHO] that is not the key. */
private const val SAID = "Rejected credential"

private const val OPENAI_ERROR =
    """{"error":{"message":"$ECHO","type":"invalid_request_error","param":null,"code":"invalid_value"}}"""

private const val FAILED_RESPONSE =
    """{"type":"response.failed","response":{"id":"resp_scripted","status":"failed","output":[],""" +
        """"error":{"code":"invalid_prompt","message":"$ECHO"}}}"""

private const val LOG_WAIT_MS = 10_000L
private const val LOG_POLL_MS = 5L

class InBandKeyEchoTest {
    @Test
    fun `a chat error chunk naming the sent key reaches no line and no log with it`(@TempDir tmp: Path) =
        keyStaysHere(tmp, { chat() }) {
            chatText("Working on it.")
            event(OPENAI_ERROR)
        }

    @Test
    fun `an Anthropic error event naming the sent key reaches no line and no log with it`(@TempDir tmp: Path) =
        keyStaysHere(tmp, { anthropic() }) {
            anthropicStart()
            anthropicText("Working on it.")
            anthropicError("invalid_request_error", ECHO)
        }

    @Test
    fun `a failed response naming the sent key reaches no line and no log with it`(@TempDir tmp: Path) =
        keyStaysHere(tmp, { responses() }) {
            responsesStart()
            responsesText("Working on it.")
            event(FAILED_RESPONSE)
        }

    @Test
    fun `a websocket's failed response naming the sent key reaches no line and no log with it`(@TempDir tmp: Path) =
        keyStaysHere(tmp, { responsesOverWebSocket() }) {
            responsesStart()
            responsesText("Working on it.")
            event(FAILED_RESPONSE)
        }

    @Test
    fun `an error object in place of a stream naming the sent key reaches no line and no log with it`(
        @TempDir tmp: Path,
    ) = keyStaysHere(tmp, { chat() }) { body(OPENAI_ERROR) }

    private fun keyStaysHere(
        tmp: Path,
        build: suspend ScriptedHeads.() -> ScriptedHead,
        answer: ReplyScript.() -> Unit,
    ): TestResult = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply(answer))
            val head = build()

            val told = head.client.send()
            // The turn's log line is written after the client's last byte.
            withContext(Dispatchers.Default) {
                withTimeout(LOG_WAIT_MS) { while (head.log.none { SAID in it }) delay(LOG_POLL_MS) }
            }

            val line = told.error?.message.orEmpty()
            assertTrue(SAID in line, "the provider's own words still reach the person: ${told.describe()}")
            assertFalse(ScriptedLogin.FIRST in line, "the line names the key: $line")
            assertFalse(told.events.any { ScriptedLogin.FIRST in it.data }, "an event names the key: ${told.events}")
            assertFalse(head.log.any { ScriptedLogin.FIRST in it }, "the log names the key: ${head.log}")
        }
    }
}
