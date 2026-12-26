// NEW: unit test the near-identity Anthropic -> Kimi passthrough request builder — raw-field
// preservation, deep cache_control strip, block allowlist, thinking->adaptive+output_config effort
// ladder, compaction built like a turn, and sampling-strip quirk. Mirrors ChatRequestBuilderTest.
package splice.dialect.anthropic

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.core.util.LogSink

private val PASS = KimiProfileFixture().kimi("kimi")

/** The inverted defaults: a faithful passthrough, which is what the claude head rides. */
private val NEUTRAL = PassthroughQuirks(providerTag = "claude-splice")

private fun buildFull(
    json: String,
    quirks: PassthroughQuirks = PASS,
    compact: Boolean = false,
    configEffort: String? = null,
): BuiltPassthroughRequest {
    val body = AnthropicParse.parseAnthropicBody(json)
    return PassthroughRequestBuilder(quirks, configEffort)
        .build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3[1m]", compact = compact)
}

private fun build(json: String, quirks: PassthroughQuirks = PASS, compact: Boolean = false): JsonObject =
    buildFull(json, quirks, compact).req

private fun JsonObject.messages() = this["messages"]!!.jsonArray.map { it.jsonObject }
private fun JsonObject.blocks(msg: Int) = messages()[msg]["content"]!!.jsonArray.map { it.jsonObject }
private fun JsonObject.blockTypes(msg: Int) = blocks(msg).map { it["type"]?.jsonPrimitive?.content }

class PassthroughRequestBuilderTest {

    // A compaction is built EXACTLY like a turn (2026-09-05): same system, same tools and
    // tool_choice, same effort. The upstream's prompt cache is an exact-prefix match, so the old
    // compact-only shaping (tools + tool_choice dropped, a directive block appended to `system`)
    // cold-read the whole transcript on every compaction.
    @Test
    fun `compaction is built byte-identical to a turn`() {
        val body = """{"model":"m","system":[{"type":"text","text":"be brief"}],
            "tools":[{"name":"run","input_schema":{"type":"object"}}],"tool_choice":{"type":"auto"},
            "thinking":{"type":"enabled","budget_tokens":40000},
            "messages":[{"role":"user",
                "content":"Your task is to create a detailed summary of the conversation so far."}]}"""
        for (quirks in listOf(PASS, NEUTRAL)) {
            val turn = buildFull(body, quirks = quirks)
            val compaction = buildFull(body, quirks = quirks, compact = true)
            assertEquals(turn.req.toString(), compaction.req.toString(), "quirks ${quirks.providerTag}")
            assertEquals(turn.meta.reasoning.effort, compaction.meta.reasoning.effort)
            assertTrue(compaction.meta.compact && !turn.meta.compact, "meta still names the turn kind")
        }
    }

    @Test
    fun `a compact turn invents no system field`() {
        val req = build("""{"model":"m","messages":[{"role":"user","content":"summarize"}]}""", compact = true)
        assertNull(req["system"])
    }

    @Test
    fun `model is replaced with upstream id and stream forced true`() {
        val req = build("""{"model":"claude-sonnet","messages":[{"role":"user","content":"hi"}],"stream":false}""")
        assertEquals("k3", req["model"]?.jsonPrimitive?.content)
        assertEquals(true, req["stream"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun `unknown top-level fields ride through verbatim`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],
                "max_tokens":256,"stop_sequences":["X"],"metadata":{"user_id":"u1"},"vendor_flag":"keep"}""",
        )
        assertEquals("keep", req["vendor_flag"]?.jsonPrimitive?.content)
        assertEquals(256, req["max_tokens"]?.jsonPrimitive?.content?.toInt())
        assertEquals("X", req["stop_sequences"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("u1", req["metadata"]!!.jsonObject["user_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `cache_control is deep-stripped from system, message blocks, and tools`() {
        val req = build(
            """{"model":"m",
                "system":[{"type":"text","text":"sys","cache_control":{"type":"ephemeral"}}],
                "messages":[{"role":"user","content":[
                    {"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}
                ]}],
                "tools":[{"name":"run","input_schema":{"type":"object"},"cache_control":{"type":"ephemeral"}}]}""",
        )
        assertFalse(req.toString().contains("cache_control"))
    }

    @Test
    fun `disallowed blocks are dropped while native references survive at both content levels`() {
        val req = build(
            """{"model":"m","messages":[
                {"role":"user","content":[
                    {"type":"text","text":"keep"},
                    {"type":"document","source":{"type":"base64","data":"x"}},
                    {"type":"tool_reference","tool_name":"z"},
                    {"type":"redacted_thinking","data":"r"},
                    {"type":"mystery_block","foo":1}
                ]},
                {"role":"user","content":[
                    {"type":"tool_result","tool_use_id":"t1","content":[
                        {"type":"text","text":"ok"},
                        {"type":"tool_reference","tool_name":"z"},
                        {"type":"document","source":{"type":"base64","data":"x"}},
                        {"type":"weird","foo":1}
                    ]}
                ]}
            ]}""",
        )
        assertEquals(listOf("text", "tool_reference"), req.blockTypes(0))
        val toolResult = req.blocks(1).single()
        val inner = toolResult["content"]!!.jsonArray.map { it.jsonObject["type"]?.jsonPrimitive?.content }
        assertEquals(listOf("text", "tool_reference"), inner)
    }

    @Test
    fun `old empty tool failures can be replayed during a turn or compaction`() {
        val body = """{"model":"m","messages":[
            {"role":"user","content":"run the tools"},
            {"role":"assistant","content":[
                {"type":"tool_use","id":"t1","name":"run","input":{}},
                {"type":"tool_use","id":"t2","name":"run","input":{}},
                {"type":"tool_use","id":"t3","name":"run","input":{}},
                {"type":"tool_use","id":"t4","name":"run","input":{}},
                {"type":"tool_use","id":"t5","name":"run","input":{}},
                {"type":"tool_use","id":"t6","name":"run","input":{}},
                {"type":"tool_use","id":"t7","name":"run","input":{}}
            ]},
            {"role":"user","content":[
                {"type":"tool_result","tool_use_id":"t1","is_error":true,"content":""},
                {"type":"tool_result","tool_use_id":"t2","is_error":true,"content":[]},
                {"type":"tool_result","tool_use_id":"t3","is_error":true},
                {"type":"tool_result","tool_use_id":"t4","is_error":true,"content":[{"type":"text","text":"   "}]},
                {"type":"tool_result","tool_use_id":"t5","is_error":true,"content":"specific failure"},
                {"type":"tool_result","tool_use_id":"t6","is_error":false,"content":""},
                {"type":"tool_result","tool_use_id":"t7","is_error":true,
                    "content":[{"type":"text","text":"structured failure"}]}
            ]},
            {"role":"assistant","content":"Noted"},
            {"role":"user","content":"continue"}
        ]}"""
        for (compact in listOf(false, true)) {
            val results = build(body, NEUTRAL, compact).blocks(2)
            val content = results.map { it.getValue("content") }
            assertEquals((1..7).map { "t$it" }, results.map { it.getValue("tool_use_id").jsonPrimitive.content })
            val errors = results.map { it.getValue("is_error").jsonPrimitive.content.toBooleanStrict() }
            assertEquals(listOf(true, true, true, true, true, false, true), errors)
            val repaired = List(4) { "Tool failed with no output." }
            assertEquals(repaired + listOf("specific failure", ""), content.take(6).map { it.jsonPrimitive.content })
            val structured = content.last().jsonArray.single().jsonObject
            assertEquals("structured failure", structured.getValue("text").jsonPrimitive.content)
        }
    }

    // --- thinking -> adaptive + output_config effort ladder --------------------------------------

    private fun thinkingReq(budget: String?): JsonObject {
        val budgetField = budget?.let { ""","budget_tokens":$it""" } ?: ""
        return build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],
                "thinking":{"type":"enabled"$budgetField}}""",
        )
    }

    private fun JsonObject.effort() = this["output_config"]!!.jsonObject["effort"]?.jsonPrimitive?.content
    private fun JsonObject.thinkingShape() = this["thinking"]!!.jsonObject

    @Test
    fun `enabled thinking maps to adaptive summarized with output_config`() {
        val req = thinkingReq("30000")
        assertEquals("adaptive", req.thinkingShape()["type"]?.jsonPrimitive?.content)
        assertEquals("summarized", req.thinkingShape()["display"]?.jsonPrimitive?.content)
    }

    @Test
    fun `effort ladder rungs map budget to low high max without medium`() {
        assertEquals("max", thinkingReq("24576").effort()) // >= 24576
        assertEquals("max", thinkingReq("40000").effort())
        assertEquals("high", thinkingReq("8192").effort()) // >= 8192
        assertEquals("high", thinkingReq("20000").effort())
        assertEquals("low", thinkingReq("1").effort()) // > 0
        assertEquals("low", thinkingReq("8191").effort())
        // max must not be an unchangeable default. A turn with no
        // budget, no effort of Claude Code's and no setting gets splice's default, high (it was max).
        assertEquals("high", thinkingReq(null).effort())
    }

    // Nothing expensive is configured without the user knowing or having an option to change it: a configured effort reaches kimi's wire when Claude Code names none.
    // Rewritten from PT-002's "a configured effort never moves the wire bytes", which froze max there.
    @Test
    fun `a configured effort reaches the wire for thinking-present-without-budget`() {
        val built = buildFull(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],
                "thinking":{"type":"enabled"}}""",
            configEffort = "low",
        )
        assertEquals("low", built.req.effort())
    }

    // The companion case: configEffort is not dead code — it DOES inform TurnMeta.effort, but only
    // on the one shape (`thinking` entirely absent) that never reaches kimi's wire at all, since
    // putThinking omits both `thinking` and `output_config` in that case.
    @Test
    fun `a configured effort informs meta effort only when thinking is entirely absent`() {
        val built = buildFull(
            """{"model":"m","messages":[{"role":"user","content":"hi"}]}""",
            configEffort = "low",
        )
        assertNull(built.req["thinking"])
        assertNull(built.req["output_config"])
        assertEquals("low", built.meta.reasoning.effort)
    }

    // SCH-006: a configured effort valid for another provider's vocab (CODEX_REASONING_EFFORT's
    // "medium") but not one of kimi's own rungs must never silently escalate to the priciest one.
    @Test
    fun `an unrecognized configured effort falls to the cheapest rung, never escalates to max`() {
        val built = buildFull(
            """{"model":"m","messages":[{"role":"user","content":"hi"}]}""",
            configEffort = "medium",
        )
        assertEquals("low", built.meta.reasoning.effort)
    }

    @Test
    fun `the unrecognized-effort fallback logs once per builder lifetime, not per turn`() {
        val logged = mutableListOf<String>()
        val builder = PassthroughRequestBuilder(PASS, configEffort = "medium", log = logged::add)
        val body = AnthropicParse.parseAnthropicBody("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""")
        builder.build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3", compact = false)
        builder.build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3", compact = false)
        assertEquals(1, logged.size)
    }

    @Test
    fun `disabled thinking omits both thinking and output_config`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],"thinking":{"type":"disabled"}}""",
        )
        assertNull(req["thinking"])
        assertNull(req["output_config"])
    }

    @Test
    fun `absent thinking omits both keys`() {
        val req = build("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""")
        assertNull(req["thinking"])
        assertNull(req["output_config"])
    }

    // The effort in output_config is the head's to write; the JSON schema the client asks its answer in is not, and it
    // used to vanish with the client's effort, so a client that asked for JSON got prose.
    @Test
    fun `the client's output format rides beside the mapped effort, and without thinking on its own`() {
        val format = """{"type":"json_schema","schema":{"type":"object","properties":{"title":{"type":"string"}}}}"""
        fun sent(thinking: String) = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}]$thinking,
                "output_config":{"effort":"low","format":$format}}""",
        )
        val thinks = sent(""","thinking":{"type":"enabled","budget_tokens":30000}""")
        assertEquals("low", thinks.effort())
        for (req in listOf(thinks, sent(""","thinking":{"type":"disabled"}"""), sent(""))) {
            val carried = req["output_config"]!!.jsonObject["format"]!!.jsonObject
            assertEquals("json_schema", carried["type"]?.jsonPrimitive?.content)
            assertEquals(setOf("title"), carried["schema"]!!.jsonObject["properties"]!!.jsonObject.keys)
        }
        assertNull(sent("").effort(), "an effort is sent only with the thinking it steers")
    }

    // --- tools + compaction ----------------------------------------------------------------------

    @Test
    fun `tools carry sanitized input_schema, drop strict, default description`() {
        val tool = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],
                "tools":[{"name":"run","strict":true,"input_schema":{"properties":{"a":{"type":"string"}}}}]}""",
        )["tools"]!!.jsonArray.single().jsonObject
        assertNull(tool["strict"])
        assertEquals("", tool["description"]?.jsonPrimitive?.content)
        // MFJS filled the missing object type from `properties`.
        assertEquals("object", tool["input_schema"]!!.jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `compact keeps tools and tool_choice and INHERITS the session effort`() {
        val built = buildFull(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],
                "tools":[{"name":"run","input_schema":{"type":"object"}}],
                "tool_choice":{"type":"auto"},"thinking":{"type":"enabled","budget_tokens":40000}}""",
            compact = true,
        )
        assertEquals(1, built.req["tools"]!!.jsonArray.size)
        assertEquals("auto", built.req["tool_choice"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        // v27 doctrine canary, now total: compact inherits the session's own effort — the 40k
        // budget rides the same "max" rung a non-compact turn gets, and no quirk can pin it.
        assertEquals("max", built.req.effort())
        assertEquals("max", built.meta.reasoning.effort)
    }

    // --- sampling strip quirk --------------------------------------------------------------------

    @Test
    fun `sampling params pass through when the strip quirk is off`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],"temperature":0.4,"top_p":0.9,"top_k":40}""",
        )
        assertEquals("0.4", req["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.9", req["top_p"]?.jsonPrimitive?.content)
        assertEquals("40", req["top_k"]?.jsonPrimitive?.content)
    }

    @Test
    fun `sampling params are removed when the strip quirk is on`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"hi"}],"temperature":0.4,"top_p":0.9,"top_k":40}""",
            quirks = PASS.copy(request = PASS.request.copy(stripSamplingParams = true)),
        )
        assertNull(req["temperature"])
        assertNull(req["top_p"])
        assertNull(req["top_k"])
    }

    // --- meta ------------------------------------------------------------------------------------

    @Test
    fun `meta records mirror-off reasoning, models, and effort`() {
        val meta = buildFull(
            """{"model":"claude-sonnet","messages":[{"role":"user","content":"hi"}],
                "max_tokens":512,"thinking":{"type":"enabled","budget_tokens":9000}}""",
        ).meta
        // mirror must be a no-op — passthrough emits real thinking blocks
        assertFalse(meta.reasoning.showReasoning == ReasoningDisplay.TEXT)
        assertEquals("k3", meta.route.upstreamModel)
        assertEquals("claude-kimi--k3[1m]", meta.route.originalModel)
        assertEquals("high", meta.reasoning.effort)
        assertEquals(512, meta.route.clientMaxTokens?.toInt())
        assertEquals(9000, meta.reasoning.budgetTokens?.toInt())
        assertNull(meta.reasoning.summary)
    }

    // --- NEUTRAL defaults: the faithful passthrough a real Anthropic upstream needs -------------
    //
    // Every assertion here is a deformation that would be WRONG against api.anthropic.com. They are
    // the claude head's actual contract (campaign claude-head, CH-2): kimi opts into the deformations
    // via KimiProfileFixture().kimi(), and a head that declares nothing gets its bytes forwarded as sent.

    @Test
    fun `neutral preserves cache_control everywhere kimi strips it`() {
        val req = build(
            """{"model":"m","system":[{"type":"text","text":"s","cache_control":{"type":"ephemeral"}}],
                "messages":[{"role":"user","content":[
                  {"type":"text","text":"hi","cache_control":{"type":"ephemeral"}}]}],
                "tools":[{"name":"run","description":"d","input_schema":{"type":"object"},
                  "cache_control":{"type":"ephemeral"}}]}""",
            quirks = NEUTRAL,
        )
        // prompt caching is the whole economics of a subscription head — a strip here is a silent
        // cold read on every single turn, not an error anyone would notice.
        assertEquals(
            "ephemeral",
            req["system"]!!.jsonArray[0].jsonObject["cache_control"]!!.jsonObject["type"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "ephemeral",
            req.blocks(0)[0]["cache_control"]!!.jsonObject["type"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "ephemeral",
            req["tools"]!!.jsonArray[0].jsonObject["cache_control"]!!.jsonObject["type"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `neutral forwards full JSON Schema and never invents a description`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"go"}],
                "tools":[{"name":"t","input_schema":{"type":"object","properties":{
                  "when":{"type":"string","format":"date-time"},
                  "tuple":{"type":"array","items":[{"type":"string"}]}}},"strict":true}]}""",
            quirks = NEUTRAL,
        )
        val tool = req["tools"]!!.jsonArray[0].jsonObject
        val props = tool["input_schema"]!!.jsonObject["properties"]!!.jsonObject
        // MFJS strips `format` and collapses tuple `items` — both change tool SEMANTICS upstream.
        assertEquals("date-time", props["when"]!!.jsonObject["format"]?.jsonPrimitive?.content)
        assertEquals(1, props["tuple"]!!.jsonObject["items"]!!.jsonArray.size)
        assertTrue(tool["strict"] != null, "strict is the client's field to send")
        assertNull(tool["description"], "a faithful passthrough invents nothing")
    }

    @Test
    fun `neutral passes content blocks kimi's allowlist drops`() {
        val req = build(
            """{"model":"m","messages":[{"role":"assistant","content":[
                 {"type":"redacted_thinking","data":"enc"},
                 {"type":"document","source":{"type":"text","data":"d"}},
                 {"type":"text","text":"t"}]}]}""",
            quirks = NEUTRAL,
        )
        // redacted_thinking round-trips through Claude Code; dropping it corrupts the thinking chain.
        assertEquals(listOf("redacted_thinking", "document", "text"), req.blockTypes(0))
    }

    @Test
    fun `neutral forwards thinking verbatim and leaves output_config to the client`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"go"}],
                "thinking":{"type":"enabled","budget_tokens":30000},
                "output_config":{"effort":"client-chosen"}}""",
            quirks = NEUTRAL,
        )
        val thinking = req["thinking"]!!.jsonObject
        assertEquals("enabled", thinking["type"]?.jsonPrimitive?.content)
        assertEquals(30000, thinking["budget_tokens"]?.jsonPrimitive?.content?.toInt())
        // the adaptive rewrite would replace both of these with Moonshot vocabulary
        assertEquals("client-chosen", req["output_config"]!!.jsonObject["effort"]?.jsonPrimitive?.content)
    }

    @Test
    fun `neutral forwards an explicit thinking disable instead of deleting it`() {
        val req = build(
            """{"model":"m","messages":[{"role":"user","content":"go"}],
                "thinking":{"type":"disabled"}}""",
            quirks = NEUTRAL,
        )
        // A generic Anthropic-surface vendor whose models default thinking ON must receive the
        // client's explicit disable; deleting the key silently re-enables thinking (behavior AND
        // cost). Only the adaptive rewrite (kimi) owns the omit-on-disabled rule.
        assertEquals("disabled", req["thinking"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        assertNull(req["output_config"])
    }

    @Test
    fun `an allowlist drop is reported, once per type, rather than losing content in silence`() {
        // The wall for the DeepSeek scar: its allowlist was derived from a SUPPORTED table rather
        // than from the endpoint's rejected set, so `image` and `document` were stripped from every
        // request for a whole campaign. Nothing failed -- the upstream answered normally about the
        // text it did receive, so a pasted screenshot simply had no effect. A drop is content loss
        // with no other symptom, and this asserts it cannot happen quietly again.
        val lines = mutableListOf<String>()
        val builder = PassthroughRequestBuilder(PASS, null, LogSink { message -> lines += message })
        val body = AnthropicParse.parseAnthropicBody(
            """{"model":"m","messages":[{"role":"user","content":[
                {"type":"document","source":{"type":"text","media_type":"text/plain","data":"d"}},
                {"type":"document","source":{"type":"text","media_type":"text/plain","data":"e"}},
                {"type":"search_result","source":"https://x.test","title":"t","content":[]},
                {"type":"text","text":"go"}]}]}""",
        )
        val req = builder.build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3", compact = false).req

        // The drop itself is unchanged behaviour: kimi's allowlist carries neither type.
        assertEquals(listOf("text"), req.blockTypes(0))

        val dropped = lines.filter { "block_allowlist" in it }
        assertEquals(2, dropped.size, "one line per dropped TYPE, not per block: $dropped")
        assertTrue(dropped.any { "'document'" in it }, "the dropped type must be named: $dropped")
        assertTrue(dropped.any { "'search_result'" in it }, "the dropped type must be named: $dropped")

        // Attachments re-ride every turn, so an unlatched line would repeat per block per turn.
        builder.build(body, upstreamModel = "k3", originalModel = "claude-kimi--k3", compact = false)
        assertEquals(2, lines.count { "block_allowlist" in it }, "the report must latch per type")
    }
}
