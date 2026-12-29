// The server holds its own answer directly after the input it answered. A client history that puts something of its own
// before that answer is another history, so it is sent whole instead of chained onto an order it does not have.
package splice.dialect.responses.websocket

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.dialect.responses.request.responsesRequestJson

private const val START = """{"role":"user","content":"start"}"""
private const val LATER = """{"role":"user","content":"and one more thing"}"""
private const val ANSWER = """{"role":"assistant","content":"on it"}"""
private const val ANSWERED =
    """{"type":"response.output_item.done","item":{"type":"message","role":"assistant",""" +
        """"content":[{"type":"output_text","text":"on it"}]}}"""

class ResponsesWsHistoryOrderTest {
    @Test
    fun `a message placed before the server's answer sends the whole history in the client's order`() {
        val sent = secondRequest(listOf(START, LATER, ANSWER))

        assertNull(sent["previous_response_id"], "the server holds the answer before the message, not after")
        assertEquals(items(listOf(START, LATER, ANSWER)), sent["input"])
    }

    @Test
    fun `a message placed after the server's answer chains and sends only that message`() {
        val sent = secondRequest(listOf(START, ANSWER, LATER))

        assertEquals("\"resp_0\"", sent["previous_response_id"].toString())
        assertEquals(items(listOf(LATER)), sent["input"])
    }

    /** What reaches the peer for [history], after a round the server answered "on it" to [START]. */
    private fun secondRequest(history: List<String>): JsonObject {
        val answer = { round: Int ->
            PeerReply(
                listOf(ANSWERED, """{"type":"response.completed","response":{"id":"resp_$round","output":[]}}"""),
            )
        }
        return LoopbackRig(answer = answer).use { rig ->
            runBlocking {
                checkNotNull(rig.attempt(body(listOf(START)))).events.collect()
                checkNotNull(rig.attempt(body(history))).events.collect()
            }
            rig.peer.requests.last()
        }
    }

    private fun body(history: List<String>) = """{"model":"gpt-6.1-sol","input":[${history.joinToString(",")}]}"""

    private fun items(history: List<String>) =
        JsonArray(history.map { responsesRequestJson.parseToJsonElement(it) })
}
