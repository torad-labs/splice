// A websocket round the backend ends with a socket fault before any output is sent again on a fresh socket, and the
// head says so in the daemon log with the server's own words. Those words can quote a header of the request: a
// refusal that names the turn state it refused. The fallback line already drops such a value (fix 4, Oct 27); the
// fresh-socket line before it wrote the same words whole.
package splice.head.transport

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientRequest
import splice.head.scripted.Transport
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

/** The routing token a refusal quotes back. It must never reach the log. */
private const val TURN_STATE = "ts-9f3c-routing-token"

/** The socket lost its chain, as the backend says it, quoting the header it refused. */
private const val CHAIN_LOST =
    """{"type":"error","error":{"type":"invalid_request_error","code":"previous_response_not_found",""" +
        """"message":"Previous response not found; request headers were {\"x-codex-turn-state\":\"$TURN_STATE\"}"}}"""

private const val SESSION = "5d0f6c1e-7a44-4a1b-9a2e-3c1b6f0d8e21"

class WsFreshSocketLogTest {
    @Test
    fun `the fresh-socket line keeps the server's reason and drops a header value it quotes`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(reply { event(CHAIN_LOST) }, reply { responsesAnswer("after a fresh socket") })
                val head = responsesOverWebSocket()

                val answer = head.client.send(ClientRequest(session = SESSION))

                assertEquals("after a fresh socket", answer.text, "the fresh socket answered: ${answer.describe()}")
                assertEquals(
                    listOf(Transport.WEBSOCKET, Transport.WEBSOCKET),
                    provider.requests.map { it.transport },
                    "one round on each socket, none over HTTP",
                )
                val line = head.log.single { "sending again on a fresh socket" in it }
                assertTrue("websocket previous_response_not_found before any output" in line, "the reason: $line")
                assertTrue("Previous response not found" in line, "the server's words: $line")
                assertTrue("session=$SESSION" in line, "the session it belongs to: $line")
                assertTrue("\"x-codex-turn-state\":\"[redacted]\"" in line, "the header's name stays: $line")
                assertFalse(TURN_STATE in line, "its value does not: $line")
            }
        }
}
