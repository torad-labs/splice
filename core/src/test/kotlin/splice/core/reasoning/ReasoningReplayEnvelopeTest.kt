// DR-76 (fresh-eyes sweep): JsonNull IS a JsonPrimitive whose .content is the literal "null" —
// a Responses reasoning item carrying "encrypted_content": null minted an envelope holding the
// four bytes n-u-l-l as its ciphertext, and a null-carrying envelope decoded into a poisoned
// reasoning item replayed upstream. The JsonScalars read (the ResponsesReasoningReplay sibling
// idiom) makes JSON-null and absent the same no-envelope / dropped answer on BOTH paired sides.
package splice.core.reasoning

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.util.LogSink
import java.util.Base64

class ReasoningReplayEnvelopeTest {
    @Test
    fun `readable reasoning content survives encrypted envelope roundtrip without changing v1`() {
        val item = Json.parseToJsonElement(
            """{"type":"reasoning","id":"rs_content","encrypted_content":"cipher",
            "summary":[{"type":"summary_text","text":"model summary"}],
            "content":[{"type":"reasoning_text","text":"model readable content"}]}""",
        ).jsonObject
        val encoded = checkNotNull(ReasoningReplay.encodeReasoningEnvelope(item))
        assertEquals(item, ReasoningReplay.decodeReasoningEnvelope(encoded))

        // Transcripts hold v1 envelopes, so what is written stays v1 and one written long ago still reads.
        val written = Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8)
        assertEquals("""{"tag":"splice-reasoning","v":1,"item":{""", written.substringBefore("\"id\""), written)
        val kept = """{"tag":"splice-reasoning","v":1,"item":{"id":"rs_1","encrypted_content":"ciphertext"}}"""
        assertEquals(
            Json.parseToJsonElement(
                """{"type":"reasoning","id":"rs_1","encrypted_content":"ciphertext","summary":[]}""",
            ),
            ReasoningReplay.decodeReasoningEnvelope(Base64.getEncoder().encodeToString(kept.toByteArray())),
        )
    }

    @Test
    fun `a JSON-null encrypted_content mints no envelope - DR-76`() {
        val item = buildJsonObject {
            put("id", JsonPrimitive("rs_1"))
            put("encrypted_content", JsonNull)
        }
        assertNull(ReasoningReplay.encodeReasoningEnvelope(item))
    }

    @Test
    fun `a JSON-null id mints no envelope - DR-76`() {
        val item = buildJsonObject {
            put("id", JsonNull)
            put("encrypted_content", JsonPrimitive("ciphertext"))
        }
        assertNull(ReasoningReplay.encodeReasoningEnvelope(item))
    }

    @Test
    fun `an envelope carrying a JSON-null encrypted_content is dropped - DR-76`() {
        val envelope = """{"tag":"splice-reasoning","v":1,"item":{"id":"rs_1","encrypted_content":null}}"""
        val data = Base64.getEncoder().encodeToString(envelope.toByteArray(Charsets.UTF_8))
        assertNull(ReasoningReplay.decodeReasoningEnvelope(data, LogSink { }))
    }
}
