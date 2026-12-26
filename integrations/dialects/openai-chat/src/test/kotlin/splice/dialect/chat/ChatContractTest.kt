package splice.dialect.chat

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.upstream.RoundBody

class ChatContractTest {
    @Test
    fun `chat canonical request matches the golden bytes`() {
        val anthropic =
            """{"model":"claude-kimi--kimi-k2","stream":true,"max_tokens":1024,""" +
                """"system":"You are Splice, a contract fixture.",""" +
                """"messages":[{"role":"user","content":"Ping."}]}"""
        val body = AnthropicParse.parseAnthropicBody(anthropic).typed
        val req = ChatRequestBuilder(ChatQuirks(providerTag = "kimi"))
            .build(body, upstreamModel = "kimi-k2", compact = false)
            .req
        val golden = requireNotNull(javaClass.getResource("/contract/chat-canonical.json"))
        assertArrayEquals(golden.readBytes(), RoundBody.Tree(req).bytes())
    }
}
