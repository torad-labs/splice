package splice.dialect.anthropic

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.upstream.RoundBody

class PassthroughContractTest {
    @Test
    fun `passthrough canonical request matches the golden bytes`() {
        val anthropic =
            """{"model":"claude-kimi--k3","stream":true,"max_tokens":1024,""" +
                """"system":"You are Splice, a contract fixture.",""" +
                """"messages":[{"role":"user","content":"Ping."}]}"""
        val golden = requireNotNull(javaClass.getResource("/contract/passthrough-canonical.json"))
        assertArrayEquals(golden.readBytes(), requestBytes(anthropic))
    }

    @Test
    fun `passthrough writes Unicode as UTF-8 and escapes quotes, backslashes and controls`() {
        val anthropic =
            """{"model":"claude-kimi--k3","stream":true,"max_tokens":1024,""" +
                """"messages":[{"role":"user","content":"Café 東京 🚀\n\"one  two\"\tC:\\src"}]}"""
        val golden = requireNotNull(javaClass.getResource("/contract/passthrough-utf8.json"))
        assertArrayEquals(golden.readBytes(), requestBytes(anthropic))
    }

    private fun requestBytes(anthropic: String): ByteArray {
        val body = AnthropicParse.parseAnthropicBody(anthropic)
        val req = PassthroughRequestBuilder(KimiProfileFixture().kimi("kimi"))
            .build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3[1m]", compact = false)
            .req
        return RoundBody.Tree(req).bytes()
    }
}
