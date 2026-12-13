package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesBackendQuirks
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesReasoningQuirks
import splice.dialect.responses.ResponsesRequestControlQuirks
import splice.dialect.responses.ResponsesServiceTierSupport
import splice.dialect.responses.ResponsesToolQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning
import splice.dialect.responses.reasoning.RequestEncryptedReasoning
import splice.dialect.responses.tools.ToolDeferralPolicy
import splice.upstream.RoundBody

// The codex quirk profile, mirrored from CodexProvider.defaultQuirks() (:providers-codex DEPENDS ON
// this module, never the reverse — the dialect can never import a concrete provider).
private fun codexProfileQuirks(toolSurface: ToolDeferralPolicy? = null) = ResponsesQuirks(
    providerTag = "claudex",
    lite = ResponsesLiteQuirks(
        responsesLiteModelRegex = Regex("gpt-5\\.6|gpt-6", RegexOption.IGNORE_CASE),
        emitEmptyLiteInstructions = false,
        // Mirrored from CodexQuirks (V4-31): dialect no longer defaults these, so a
        // provider-neutral lite opt-in omits them. This profile must declare them.
        liteTextVerbosity = "low",
    ),
    reasoning = ResponsesReasoningQuirks(
        summaryDelivery = "sequential_cutoff",
    ),
    tools = ResponsesToolQuirks(
        forceStrictFalse = true,
        normalizeToolSchemas = true,
        toolSurface = toolSurface,
    ),
    request = ResponsesRequestControlQuirks(
        serviceTier = ResponsesServiceTierSupport.UNSUPPORTED,
        emitMaxOutputTokens = false,
        emitSafetyIdentifier = false,
    ),
    backend = ResponsesBackendQuirks(
        sendClientMetadata = true,
    ),
)

class ResponsesContractTest {
    private val canonicalAnthropic =
        """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":1024,""" +
            """"system":"You are Splice, a contract fixture.",""" +
            """"messages":[{"role":"user","content":"Ping."}]}"""

    private fun canonicalOpts() = BuildOptions(
        compact = false,
        models = ModelIds(
            original = "claude-codex--gpt-5.6-sol",
            upstream = "gpt-5.6-sol",
        ),
        reasoning = RequestedReasoning(
            effort = "high",
            summary = "detailed",
            display = ReasoningDisplay.TEXT,
        ),
        handoff = ReasoningHandoff(
            replay = InjectPriorReasoning(false),
            includeEncrypted = RequestEncryptedReasoning(true),
            decode = { null },
        ),
        sessionId = "contract-fixture",
    )

    @Test
    fun `responses canonical request matches the golden bytes`() {
        // Provider-neutral request: no emitStrict, no toolSurface, no empty-instructions field.
        // Lite shape here is opted in via responsesLiteModelRegex, not a dialect default.
        val parsed = AnthropicParse.parseAnthropicBody(canonicalAnthropic)
        val req = ResponsesRequestBuilder(
            ResponsesQuirks(
                providerTag = "claudex",
                lite = ResponsesLiteQuirks(
                    responsesLiteModelRegex = Regex("gpt-5\\.6|gpt-6", RegexOption.IGNORE_CASE),
                ),
            ),
        )
            .build(parsed.typed, parsed.raw, canonicalOpts())
            .req
        assertFalse("instructions" in req, "current codex-rs omits the empty field")
        assertGoldenContract("responses-canonical", req)
    }

    @Test
    fun `responses codex profile pins strict false on every function tool`() {
        // The second tool arrives with its OWN "strict":true (review 2026-07-25, comment 1): the
        // golden must still pin "strict":false for it, or a forceStrictFalse regression that lets
        // a tool's own strict value pass through (ToolSurface.kt functionToolObject) would stay
        // green — the prior fixture only ever exercised a tool with no strict field at all.
        val toolBody = """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":1024,""" +
            """"system":"You are Splice, a contract fixture.",""" +
            """"tools":[{"name":"Read","input_schema":{"type":"object"}},""" +
            """{"name":"Bash","input_schema":{"type":"object"},"strict":true}],""" +
            """"messages":[{"role":"user","content":"Ping."}]}"""
        val parsed = AnthropicParse.parseAnthropicBody(toolBody)
        val req = ResponsesRequestBuilder(codexProfileQuirks())
            .build(parsed.typed, parsed.raw, canonicalOpts())
            .req
        assertFalse("instructions" in req, "current codex-rs omits the empty field")
        assertFalse("max_output_tokens" in req, "the mirrored endpoint profile retains uncapped generation")
        assertGoldenContract("responses-codex-profile", req)
    }

    @Test
    fun `responses tool search pins the eager array, absent deferred tools, and the tool_search object`() {
        val mcpTools = (1..12).joinToString(",") {
            """{"name":"mcp__exa__tool_$it","input_schema":{"type":"object"}}"""
        }
        val toolBody = """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":1024,""" +
            """"system":"You are Splice, a contract fixture.",""" +
            """"tools":[{"name":"Read","input_schema":{"type":"object"}},$mcpTools],""" +
            """"messages":[{"role":"user","content":"Ping."}]}"""
        val parsed = AnthropicParse.parseAnthropicBody(toolBody)
        val quirks = codexProfileQuirks(toolSurface = ToolDeferralPolicy(minDeferred = 4))
        val req = ResponsesRequestBuilder(quirks)
            .build(parsed.typed, parsed.raw, canonicalOpts())
            .req
        assertFalse("max_output_tokens" in req, "tool search does not change the endpoint output-cap policy")
        assertGoldenContract("responses-tool-search", req)
    }

    private fun assertGoldenContract(name: String, req: JsonObject) {
        val golden = requireNotNull(javaClass.getResource("/contract/$name.json")) { "Missing contract/$name.json" }
        assertArrayEquals(golden.readBytes(), RoundBody.Tree(req).bytes(), name)
    }
}
