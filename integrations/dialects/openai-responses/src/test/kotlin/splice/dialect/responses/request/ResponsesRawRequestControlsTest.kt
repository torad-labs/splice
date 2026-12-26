package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.failure.Decline
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesRequestControlQuirks
import splice.dialect.responses.ResponsesServiceTierSupport
import splice.dialect.responses.admission.ResponsesLeftOut
import splice.dialect.responses.reasoning.InjectPriorReasoning

class ResponsesRawRequestControlsTest {
    private val quirks = ResponsesQuirks(providerTag = "openai", lite = ResponsesLiteQuirks())

    @Test
    fun `raw sampling controls survive alongside token and effort controls`() {
        val request = build(
            ""","max_tokens":7300,"temperature":0.35,"top_p":0.8,"output_config":{"effort":"low"}""",
        )

        assertEquals("0.35", request["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.8", request["top_p"]?.jsonPrimitive?.content)
        assertEquals("7300", request["max_output_tokens"]?.jsonPrimitive?.content)
        assertNull(request["max_tokens"])
        assertEquals("low", request["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
    }

    @Test
    fun `a mid-conversation system effort controls the current Responses turn`() {
        val parsed = AnthropicParse.parseAnthropicBody(
            """{"model":"m","output_config":{"effort":"high"},"messages":[
                {"role":"user","content":"before"},
                {"role":"assistant","content":"done"},
                {"role":"system","content":[],"output_config":{"effort":"low"}},
                {"role":"user","content":"after"}]}""",
        )

        val request = ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options()).req

        assertEquals("low", request["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
    }

    @Test
    fun `an explicit request effort keeps its established precedence over a system effort change`() {
        val parsed = AnthropicParse.parseAnthropicBody(
            """{"model":"m","effort":"max","output_config":{"effort":"high"},"messages":[
                {"role":"user","content":"before"},
                {"role":"assistant","content":"done"},
                {"role":"system","content":[],"output_config":{"effort":"low"}},
                {"role":"user","content":"after"}]}""",
        )

        val request = ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options()).req

        assertEquals("max", request["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
    }

    @Test
    fun `source service tiers map to their public Responses semantics`() {
        listOf(
            "auto" to "auto",
            "standard_only" to "default",
        ).forEach { (source, expected) ->
            val request = build(""","service_tier":"$source"""")
            assertEquals(expected, request["service_tier"]?.jsonPrimitive?.content, source)
        }
    }

    @Test
    fun `controls without an equivalent Responses meaning are declined`() {
        listOf(
            ""","top_k":40""" to "TOP_K",
            ""","speed":"standard"""" to "SPEED",
            ""","speed":"fast"""" to "SPEED",
        ).forEach { (fields, expected) -> assertEquals(expected, declinedFeature(fields), fields) }
    }

    @Test
    fun `stop sequences are admitted, stay off the wire, and reach the turn the stream is cut by`() {
        val fields = ""","stop_sequences":["</block>","","END"]"""
        assertNull(declinedFeature(fields))
        val parsed = AnthropicParse.parseAnthropicBody(body(fields))
        val built = ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options())
        assertNull(built.req["stop_sequences"])
        assertNull(built.req["stop"])
        assertEquals(listOf("</block>", "END"), built.meta.route.stopSequences)
    }

    @Test
    fun `source root controls without a Responses equivalent are declined`() {
        listOf(
            ",\"container\":\"container_123\"" to "CONTAINER",
            ",\"inference_geo\":\"us\"" to "INFERENCE_GEO",
            ",\"user_profile_id\":\"profile_123\"" to "USER_PROFILE_ID",
            ",\"workspace_id\":\"workspace_123\"" to "WORKSPACE_ID",
            ",\"max_tokens\":0" to "CACHE_ONLY_WARMUP",
        ).forEach { (fields, expected) ->
            assertEquals(expected, declinedFeature(fields), fields)
            assertEquals(emptyList<String>(), leftOut(fields), "a control splice knows is never left out: $fields")
        }
    }

    @Test
    fun `a hint whose value splice does not know is left out of the request and named`() {
        listOf(
            ""","cache_control":{"type":"persistent"}""" to "cache_control",
            ""","service_tier":"priority"""" to "service_tier",
            ""","reasoning":{"context":"session"}""" to "reasoning.context",
        ).forEach { (fields, name) ->
            assertNull(declinedFeature(fields), fields)
            assertEquals(listOf(name), leftOut(fields), fields)
            assertEquals(build(""), build(fields), fields)
        }
    }

    @Test
    fun `a hint whose value splice knows is not named`() {
        listOf(
            ""","cache_control":{"type":"ephemeral"}""",
            ""","service_tier":"auto"""",
            ""","reasoning":{"context":"all_turns"}""",
            ""","reasoning":{"effort":"high","context":null}""",
        ).forEach { fields -> assertEquals(emptyList<String>(), leftOut(fields), fields) }
    }

    @Test
    fun `valid root cache hints leave automatic Responses caching in control`() {
        listOf(
            """{"type":"ephemeral"}""",
            """{"type":"ephemeral","ttl":"5m"}""",
            """{"type":"ephemeral","ttl":"1h"}""",
        ).forEach { hint ->
            val fields = ""","cache_control":$hint"""
            assertNull(declinedFeature(fields), fields)
            val request = build(fields)
            assertNull(request["cache_control"])
            assertNull(request["prompt_cache_options"])
            assertNull(request["prompt_cache_breakpoint"])
        }
    }

    @Test
    fun `client diagnostics are dropped and the turn is sent`() {
        val fields = ""","diagnostics":{"previous_message_id":"msg_123"}"""

        assertNull(declinedFeature(fields))
        assertNull(build(fields)["diagnostics"])
    }

    @Test
    fun `every field Claude Code 2_1_321 sends is admitted, and the two no model reads stay off the wire`() {
        val fields = ""","system":"s","tools":[],"metadata":{"user_id":"u"},"max_tokens":128000,"stream":true,""" +
            """"thinking":{"type":"adaptive"},"output_config":{"effort":"high"},""" +
            """"context_management":{"edits":[{"type":"clear_thinking_20251015","keep":"all"}]},""" +
            """"diagnostics":{"previous_message_id":"msg_1"}"""

        assertNull(declinedFeature(fields))
        val request = build(fields)
        assertNull(request["context_management"])
        assertNull(request["diagnostics"])
    }

    @Test
    fun `a field splice does not know is left out of the request and named`() {
        listOf(
            ""","mcp_servers":[{"type":"url","url":"https://example.invalid","name":"x"}]""" to "mcp_servers",
            ""","sampling_seed":7""" to "sampling_seed",
            ""","client_telemetry":{"tick":1}""" to "client_telemetry",
        ).forEach { (fields, name) ->
            assertNull(declinedFeature(fields), fields)
            assertEquals(listOf(name), leftOut(fields), fields)
            assertEquals(build(""), build(fields), fields)
        }
    }

    @Test
    fun `source metadata remains an accepted non-wire hint`() {
        val fields = ""","metadata":{"user_id":"actor-123"}"""

        assertNull(declinedFeature(fields))
        assertNull(build(fields)["metadata"])
    }

    @Test
    fun `an explicit null output format means no output format`() {
        val fields = ""","output_config":{"format":null}"""
        assertNull(declinedFeature(fields))
        assertNull(build(fields)["text"])
    }

    @Test
    fun `providers without an equivalent service tier decline the source control`() {
        val unsupported = quirks.copy(
            request = ResponsesRequestControlQuirks(serviceTier = ResponsesServiceTierSupport.UNSUPPORTED),
        )
        val body = AnthropicParse.parseAnthropicBody(body(""","service_tier":"auto""""))
        val cause = ResponsesOutputSchema.refusal(body.typed, body.raw, unsupported)?.cause
        assertEquals("SERVICE_TIER", (cause?.why as? Decline.Untranslatable)?.what?.name)
        assertEquals(emptyList<String>(), ResponsesLeftOut(unsupported).of(body))
    }

    private fun leftOut(fields: String): List<String> =
        ResponsesLeftOut(quirks).of(AnthropicParse.parseAnthropicBody(body(fields)))

    private fun declinedFeature(fields: String): String? {
        val body = AnthropicParse.parseAnthropicBody(body(fields))
        val cause = ResponsesOutputSchema.refusal(body.typed, body.raw)?.cause
        return (cause?.why as? Decline.Untranslatable)?.what?.name
    }

    private fun build(fields: String): JsonObject {
        val parsed = AnthropicParse.parseAnthropicBody(body(fields))
        return ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options()).req
    }

    private fun body(fields: String): String =
        """{"model":"m","messages":[{"role":"user","content":"hi"}]$fields}"""

    private fun options(): BuildOptions = BuildOptions(
        compact = false,
        models = ModelIds(original = "claude-openai--gpt-4.1", upstream = "gpt-4.1"),
        reasoning = RequestedReasoning(effort = null, summary = null, display = ReasoningDisplay.OFF),
        handoff = ReasoningHandoff(replay = InjectPriorReasoning(false), decode = { null }),
    )
}
