// NEW: the output cap a chat upstream is sent. Anthropic max_tokens counts the answer; a chat vendor counts its hidden
// reasoning in the cap too, so a small cap is sent with room to reason first (ReasoningRoom).
package splice.dialect.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse

private val REASONING_VENDOR = ChatQuirks(providerTag = "kimi")

private fun capped(json: String, quirks: ChatQuirks = REASONING_VENDOR): JsonObject =
    ChatRequestBuilder(quirks)
        .build(AnthropicParse.parseAnthropicBody(json).typed, upstreamModel = "kimi-k2", compact = false)
        .req

class ChatOutputCapTest {
    @Test
    fun `a small cap is sent with room for the reasoning the request asks for`() {
        // Claude Code auto mode opens each review with a 64-token request. A vendor that counts reasoning in the cap
        // spent all 64 reasoning and wrote nothing, and Claude Code sent the review five times.
        val req = capped("""{"model":"m","max_tokens":64,"messages":[{"role":"user","content":"x"}]}""")
        assertEquals("high", req["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("4096", req["max_tokens"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a cap that already has room goes upstream as the client wrote it`() {
        val req = capped("""{"model":"m","max_tokens":32000,"messages":[{"role":"user","content":"x"}]}""")
        assertEquals("32000", req["max_tokens"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a vendor that is not asked to reason keeps the small cap`() {
        val req = capped(
            """{"model":"m","max_tokens":64,"messages":[{"role":"user","content":"x"}]}""",
            quirks = REASONING_VENDOR.withReasoningEffortToml(false),
        )
        assertFalse(req.containsKey("reasoning_effort"))
        assertEquals("64", req["max_tokens"]?.jsonPrimitive?.content)
    }
}
