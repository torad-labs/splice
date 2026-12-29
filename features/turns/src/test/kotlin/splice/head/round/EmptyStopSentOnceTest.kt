// An answer that ends at the client's own stop string with nothing before it is what the client asked for: the
// provider is asked once, and the client reads the ending that names the stop.
package splice.head.round

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientRequest
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val STOP = "</block>"

/** The backend sent no delta and no item: the answer, the stop string alone, is only in the final snapshot. */
private const val STOP_IN_SNAPSHOT =
    """{"type":"response.completed","response":{"id":"resp_stop","status":"completed","output":[""" +
        """{"type":"message","content":[{"type":"output_text","text":"$STOP"}]}],""" +
        """"usage":{"input_tokens":12,"output_tokens":3}}}"""

class EmptyStopSentOnceTest {
    @Test
    fun `an answer that is only the requested stop string is not asked for again`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { event(STOP_IN_SNAPSHOT) })
            val stops = buildJsonObject { putJsonArray("stop_sequences") { add(JsonPrimitive(STOP)) } }

            val answer = responses().client.send(ClientRequest(extra = stops))

            assertEquals("stop_sequence", answer.stopReason, answer.describe())
            assertEquals("", answer.text, answer.describe())
            assertEquals(1, provider.requests.size, "the provider answered the request the first time")
        }
    }
}
