// NEW: the controls a client's request names beside its messages, on a chat head: the sampling values and the JSON
// schema its answer must follow. All three used to be dropped without a word.
package splice.dialect.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.RequestFeature
import splice.core.parse.AnthropicParse

private const val SCHEMA_JSON = """{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}"""

private fun controlled(fields: String, quirks: ChatQuirks = ChatQuirks(providerTag = "chat")): JsonObject {
    val body = AnthropicParse.parseAnthropicBody("""{"model":"m","messages":[{"role":"user","content":"hi"}]$fields}""")
    return ChatRequestBuilder(quirks).build(body.typed, upstreamModel = "m", compact = false, raw = body.raw).req
}

private fun refusal(fields: String) = ChatOutputFormat().refusal(Json.parseToJsonElement("{$fields}") as JsonObject)

class ChatRequestControlsTest {

    @Test
    fun `the client's temperature and top_p reach the vendor`() {
        val req = controlled(""","temperature":0,"top_p":0.8""")
        assertEquals("0", req["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.8", req["top_p"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a request that names no control, or a vendor that refuses sampling, is sent none`() {
        val bare = controlled(""","temperature":null,"output_config":{"effort":"low","format":null}""")
        for (field in listOf("temperature", "top_p", "response_format")) assertFalse(field in bare, field)
        val refusing = ChatQuirks(providerTag = "chat", capabilities = ChatCapabilityQuirks(supportsSampling = false))
        val req = controlled(""","temperature":0,"top_p":0.8""", refusing)
        assertFalse("temperature" in req)
        assertFalse("top_p" in req)
    }

    @Test
    fun `the client's output schema reaches the vendor as a json_schema response_format`() {
        val format = """{"type":"json_schema","schema":$SCHEMA_JSON}"""
        val sent = Json.parseToJsonElement(
            """{"type":"json_schema","json_schema":{"name":"structured_output","schema":$SCHEMA_JSON}}""",
        )
        assertEquals(sent, controlled(""","output_config":{"effort":"low","format":$format}""")["response_format"])
        assertEquals(sent, controlled(""","output_format":$format""")["response_format"])
        assertNull(refusal(""""output_config":{"format":$format}"""))
    }

    @Test
    fun `an output format this dialect cannot carry is declined, not dropped`() {
        val declined = FailureCause.Splice.Declined(Decline.Untranslatable(RequestFeature.OUTPUT_FORMAT))
        listOf(
            """"output_config":{"format":{"type":"json_schema"}}""",
            """"output_config":{"format":{"type":"grammar","schema":$SCHEMA_JSON}}""",
            """"output_format":"json"""",
        ).forEach { assertEquals(declined, refusal(it)?.cause, it) }
        assertNull(refusal(""""output_config":{"effort":"low"}"""))
    }
}
