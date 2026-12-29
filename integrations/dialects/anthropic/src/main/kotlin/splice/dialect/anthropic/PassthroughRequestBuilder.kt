// NEW: (no Node source) Anthropic Messages -> an Anthropic-surface upstream. The body is preserved
// (unknown fields ride through verbatim) and only these happen unconditionally: `model` is retargeted
// and `stream` is forced. A compact turn is built EXACTLY like any other turn (2026-09-05, operator
// law): same system, same tools and tool_choice, same effort. The compact-only reshaping this builder
// used to do (tools + tool_choice dropped, a directive appended to `system`, an effort pin) moved the
// upstream's prompt-cache prefix from token zero, so every compaction read the transcript cold.
// `compact` reaches TurnMeta for the response side only.
//
// EVERY OTHER TRANSFORM IS A DECLARED QUIRK, OFF BY DEFAULT (see PassthroughQuirks): cache_control
// stripping, the content-block allowlist, MFJS schema rewriting, and the adaptive-thinking +
// output_config.effort ladder. They were hardcoded while Kimi was the only consumer; a faithful
// upstream (api.anthropic.com) needs its prompt-cache markers, full JSON Schema, and its own
// thinking config to survive the trip. `PassthroughQuirksDefaults.kimi(tag)` is the one definition
// of Kimi's set, and its bytes are frozen by PassthroughGoldenTest.
//
// Invariants that hold for every head: a thinking block that rides passes VERBATIM (signature
// included), and the effort ladder never emits "medium" (Kimi vocab is low|high|max). A head whose
// upstream verifies signatures drops the thinking that upstream did not mint (V4-455).
//
// SPLIT (2026-08-17, concentration campaign): the JSON-shaping and turn-metadata responsibilities
// that used to live here now ride dedicated collaborators in this package (PassthroughQuirks,
// PassthroughWireKeys, PassthroughCacheControl, PassthroughFieldCopier, PassthroughMessageScrubber,
// PassthroughToolSanitizer, PassthroughThinking, PassthroughEffortLadder,
// BuiltPassthroughRequest, PassthroughTurnMeta). This file keeps only the public entry point and
// the fixed emission order of build().
package splice.dialect.anthropic

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ToolSurfaceRules
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.upstream.ToolNameShortener
import splice.upstream.memory.MessageFragmentContext

internal class PassthroughRequestBuilder(
    private val quirks: PassthroughQuirks,
    private val configEffort: String? = null,
    private val log: LogSink = LogSink(DaemonLog::write),
    private val names: ToolNameShortener = ToolNameShortener(),
) {

    // V4-32: ONE shortener for every name this builder rewrites (a declaration, a replayed call, a
    // named tool_choice), handed in by the provider so the stream translator shares it and can
    // restore what was shortened here.
    private val cache = PassthroughCacheControl(quirks.request.stripCacheControl)
    private val fields = PassthroughFieldCopier(quirks, cache)
    private val messages = PassthroughMessageScrubber(quirks, cache, names, log)
    private val tools = PassthroughToolSanitizer(quirks, cache, names)
    private val thinking = PassthroughThinking(quirks, configEffort, log, cache)
    private val turnMeta = PassthroughTurnMeta()

    public fun build(
        body: AnthropicTurnBody,
        upstreamModel: String,
        originalModel: String,
        compact: Boolean,
        policy: ToolSurfaceRules? = body.typed.tools as? ToolSurfaceRules,
    ): BuiltPassthroughRequest {
        val raw = body.raw
        val typed = body.typed
        val effort = thinking.effortLadder(typed, raw)
        val context = if (names.active) {
            null
        } else {
            MessageFragmentContext.key(
                buildJsonObject {
                    put("request", MessageFragmentContext.of(typed, raw))
                    put("upstream_model", upstreamModel)
                    put("original_model", originalModel)
                    put("effort", effort)
                },
            )
        }

        val req = buildJsonObject {
            fields.copyUnhandledFields(this, raw)
            put(MODEL, upstreamModel)
            put(STREAM, true)
            raw[SYSTEM]?.let { put(SYSTEM, cache.stripCacheControl(it)) }
            raw[MESSAGES]?.let { put(MESSAGES, messages.scrubMessages(it, context)) }
            tools.sanitizeTools(raw[TOOLS], typed.stream, raw[MESSAGES], policy)
                ?.let { put(TOOLS, it) }
            raw[TOOL_CHOICE]?.let { put(TOOL_CHOICE, tools.toolChoice(it)) }
            thinking.putThinking(this, typed, raw, effort)
        }

        val meta = turnMeta.turnMeta(typed, compact, originalModel, upstreamModel, effort)
        return BuiltPassthroughRequest(req, meta)
    }
}
