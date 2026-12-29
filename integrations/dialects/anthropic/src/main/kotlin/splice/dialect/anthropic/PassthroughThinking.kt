// NEW: the thinking -> wire mapping — split out of PassthroughRequestBuilder.kt (2026-08-17,
// concentration campaign). The two members that take the typed request and decide what reaches
// `thinking`/`output_config` on the wire. Every relocated member kept its identical name and
// argument list.
package splice.dialect.anthropic

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.LogSink
import splice.core.wire.AnthropicRequest
import java.util.concurrent.atomic.AtomicBoolean

internal class PassthroughThinking(
    private val quirks: PassthroughQuirks,
    /** v27 doctrine (Knob.EFFORT doc): compaction MUST run on the session's own effort or the
     *  warm prompt-cache prefix invalidates ("compaction ate my subscription"). This builder is
     *  stateless per-request — it has no true session memory — so the daemon's configured default
     *  effort (restart-required, stable for the head's whole lifetime) is the closest available
     *  proxy for "the session's own effort" when a turn resends no `thinking` config AT ALL — the
     *  shape with no `thinking` config. A turn that sends `thinking` and names no effort or budget
     *  sends this on the vendor's rungs, else high (Oct 28) — see [effortLadder]. */
    private val configEffort: String?,
    /** Daemon log sink (Main.persistentLogger) — same injected-with-a-process-default idiom as
     *  PassthroughTurnContext.log. Its only use here is the SCH-006 one-shot unrecognized-effort
     *  notice in [effortLadder]. */
    private val log: LogSink,
    private val cache: PassthroughCacheControl,
) {

    // SCH-006: latched the first time a configured effort that is not one of kimi's own rungs
    // falls back — visible ONCE per builder lifetime (the builder rides the whole daemon
    // process), not once per turn.
    private val configEffortFallbackWarned = AtomicBoolean(false)

    // The budget->rung mapping rides a collaborator, not this class.
    private val effortRules = PassthroughEffortLadder()

    // KIMI BYTE-IDENTITY: [sink] is the former `JsonObjectBuilder` receiver, moved to the first
    // parameter by HD-20. Every emission below keeps its position and order, and the sole call site
    // still runs LAST inside build()'s buildJsonObject, so `thinking` / `output_config` land in the
    // same place in the serialized object as before. The JSON format a client asks its answer in is no part of
    // thinking, so it rides whether the turn thinks or not.
    fun putThinking(
        sink: JsonObjectBuilder,
        typed: AnthropicRequest,
        raw: JsonObject,
        effort: String,
    ) {
        val thinking = typed.thinking
        if (!quirks.thinking.mapThinkingToAdaptive) {
            // Neutral surface: forward the raw thinking config verbatim (cache_control scrubbed) —
            // INCLUDING an explicit type:"disabled" (DR-120). Dropping the disable used to run
            // first, so a vendor whose models default thinking ON silently ran thinking anyway
            // (behavior AND cost change). Only the adaptive rewrite below owns omit-on-disabled.
            raw[THINKING]?.takeIf { thinking != null }?.let { sink.put(THINKING, cache.stripCacheControl(it)) }
            return
        }
        // absent or disabled -> OMIT thinking and its effort (never send type:"disabled" to kimi)
        val thinks = thinking != null && !thinking.disabled
        if (thinks) {
            sink.put(
                THINKING,
                buildJsonObject {
                    put("type", "adaptive")
                    put("display", "summarized")
                },
            )
        }
        val config = buildJsonObject {
            if (thinks) put("effort", effort)
            outputFormat(raw)?.let { put(CONFIG_FORMAT, it) }
        }
        if (config.isNotEmpty()) sink.put(OUTPUT_CONFIG, config)
    }

    /** The answer format the client's output_config names, its schema in the vendor's own form where the vendor takes
     *  tool schemas only in that form. */
    private fun outputFormat(raw: JsonObject): JsonElement? {
        val config = raw[OUTPUT_CONFIG] as? JsonObject
        val format = config?.get(CONFIG_FORMAT)?.takeUnless { it is JsonNull } ?: return null
        if (format !is JsonObject || !quirks.request.mfjsSanitize) return format
        val schema = format[FORMAT_SCHEMA] as? JsonObject ?: return format
        return JsonObject(format + (FORMAT_SCHEMA to MfjsSanitizer.sanitize(schema)))
    }

    /** Effort for TurnMeta when thinking is absent, and the wire rung when thinking is present.
     *
     *  Compact turns take the SAME derivation as session turns (inherit; v27) unless a pin is
     *  explicitly configured.
     *
     *  PT-002: a turn with NO thinking config AT ALL — the common shape of a Claude Code compaction
     *  call — falls back through [PassthroughEffortLadder.fallbackEffort]. That value can only ever
     *  inform TurnMeta.effort: [putThinking] omits both thinking and its effort when thinking is
     *  absent, so it never reaches the wire. When quirks.thinking.effortRungs is null there is no vendor
     *  ladder: the trimmed config token rides (or MAX if absent). When rungs are set, an unrecognized
     *  configEffort falls to the cheapest rung (SCH-006), never silently to MAX.
     *
     *  A turn that DOES send thinking reaches the wire via output_config.effort. It sends the effort
     *  Claude Code's request names, else its budget's rung, else the configured effort, else high, each
     *  on the vendor's rungs (max must not be the unchangeable default; this ends KIMI BYTE-IDENTITY's unconditional max for the effort alone). */
    fun effortLadder(typed: AnthropicRequest, raw: JsonObject): String {
        val rungs = quirks.thinking.effortRungs
        val thinking = typed.thinking
            ?: return effortRules.fallbackEffort(
                configEffort,
                quirks.providerTag,
                configEffortFallbackWarned,
                log,
                rungs,
            )
        return effortRules.onRungs(clientEffort(raw), rungs)
            ?: thinking.budgetTokens?.let { effortRules.onRungs(effortRules.budgetEffort(it), rungs) }
            ?: effortRules.configuredEffort(configEffort, quirks.providerTag, configEffortFallbackWarned, log, rungs)
    }

    /** The effort Claude Code's request names in output_config, a later message's first, as every head reads it. */
    private fun clientEffort(raw: JsonObject): String? {
        val inMessages = (raw[MESSAGES] as? JsonArray)?.asReversed()?.firstNotNullOfOrNull { askedIn(it) }
        return inMessages ?: askedIn(raw)
    }

    private fun askedIn(element: JsonElement?): String? =
        (((element as? JsonObject)?.get(OUTPUT_CONFIG) as? JsonObject)?.get("effort") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
}

private const val CONFIG_FORMAT = "format"
private const val FORMAT_SCHEMA = "schema"
