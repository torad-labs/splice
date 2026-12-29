// A websocket round that fails before the client saw any of it is served again over HTTP, and the client must see
// only that second answer. The Responses translator holds a reasoning summary that is so far only a bold heading,
// because it may turn out to be a status line, and writes it when its flow ends. On a round about to be served again
// that write is the first round's, and the HTTP answer then repeats it. Driven through a real head, over a real
// websocket and a real HTTP stream.
package splice.head.transport

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ReplyScript
import splice.head.scripted.Transport
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val HEADING = "**Planning the answer**"

class WsFallbackFlushGateTest {
    @Test
    fun `a heading held when the websocket round fails reaches the client once, from the HTTP answer`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    heldHeading()
                    event(
                        """{"type":"response.failed","response":{"id":"resp_scripted","status":"failed",""" +
                            """"error":{"code":"server_error","message":"The server had an error."}}}""",
                    )
                },
                reply {
                    heldHeading()
                    event(
                        """{"type":"response.output_item.done","output_index":0,""" +
                            """"item":{"type":"reasoning","id":"rs_1"}}""",
                    )
                    responsesMessageAfterReasoning("answered")
                    responsesCompleted(reasoningTokens = 8)
                },
            )

            val answer = responsesOverWebSocket().client.send()

            val seen = answer.describe()
            assertEquals(
                listOf(Transport.WEBSOCKET, Transport.HTTP),
                provider.requests.map { it.transport },
                "the failed websocket round is served again over HTTP: $seen",
            )
            val thinking = answer.events.filter { "thinking_delta" in it.data }.map { it.data }
            assertEquals(1, thinking.count { HEADING in it }, "the heading is shown once: $thinking")
            val opened = answer.events.filter { it.name == "content_block_start" }.map { it.data }
            assertEquals(1, opened.count { "\"thinking\"" in it }, "in one thinking block: $opened")
            assertEquals("answered", answer.text, seen)
            assertTrue(answer.completed, seen)
        }
    }

    /** A response that has so far sent only a reasoning summary that is a bare heading, which the translator holds. */
    private fun ReplyScript.heldHeading() {
        event("""{"type":"response.created","response":{"id":"resp_scripted","status":"in_progress","output":[]}}""")
        event("""{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"rs_1"}}""")
        event(
            """{"type":"response.reasoning_summary_part.added","output_index":0,"summary_index":0,""" +
                """"part":{"type":"summary_text","text":""}}""",
        )
        event(
            """{"type":"response.reasoning_summary_text.delta","output_index":0,"summary_index":0,""" +
                """"delta":"$HEADING"}""",
        )
    }
}
