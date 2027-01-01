// NEW: V4-165 (2026-09-19) — the provider's turn, shaped for the wire, split out of
// TurnPreparation (concentration: V4-165's lease guard pushed that file into the HIGH band). The
// compaction tail, the compaction request hash and the system/slot prompt layers moved verbatim;
// what is new is the guard: a provider's turn can now hold something (BuiltTurn.onEnd, a llama-server
// slot lease), and a build that throws between the provider and the drive must give it back.
// A door mode on every dialect (docs/specs/harness.md, decision 12, Modes): the harness edits a request in
// Anthropic's Messages shape, and on a head whose provider sends another dialect the edited request is built again
// here the way the turn's own was, so the dialect's own translator shapes what splice added.
package splice.head.turn

import kotlinx.serialization.json.JsonObject
import splice.core.compaction.EffectiveCompactionInstructions
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.TurnPerf
import splice.core.turn.ToolSurfaceRules
import splice.core.turn.TurnCompaction
import splice.head.GatewayIntent
import splice.head.HeadDeps
import splice.head.compact.CompactionReplay
import splice.head.port.HarnessRequest
import splice.head.surface.SurfaceBody
import splice.head.turn.review.AutoModeReview
import splice.head.turn.review.SideRequest
import splice.upstream.AdmittedTurnBuilder
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.RequestAdmission
import splice.upstream.RequestPlanner

internal class ProviderTurnBuild(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val replay: CompactionReplay,
) {
    private val prompts = TurnPrompts(provider, deps)
    private val review = AutoModeReview()
    private val side = SideRequest()
    private val direct = AdmittedTurnBuilder(provider::buildTurn)

    /** A provider without a request plan keeps its own build, including a decorator's override. */
    fun admit(parsed: AnthropicTurnBody): RequestAdmission = if (provider is RequestPlanner) {
        provider.admitRequest(parsed)
    } else {
        RequestAdmission(provider.requestRefusal(parsed), direct)
    }

    /** The original request and any harness edit share this turn's session, compaction and client context.
     *  Only the original uses the admission plan; an edit is built directly from its own Messages body. */
    inner class Turn(
        private val original: AnthropicTurnBody,
        private val compact: Boolean,
        private val sessionId: String?,
        private val perf: TurnPerf,
        private val client: String?,
        private val intent: GatewayIntent? = null,
    ) {
        val asked: JsonObject get() = original.raw

        fun initial(construct: AdmittedTurnBuilder): BuiltTurn = build(original, construct)

        /** Keep the original routing and release any extra lease the edited request acquired. The edited request
         *  goes through the wrapper the provider made for it: code mode's reads the tools and the results of the
         *  request it was built from, and the first request's knows neither what the harness added. */
        fun built(body: JsonObject, first: BuiltTurn): BuiltTurn {
            val rebound = SurfaceBody.parse(body, original.typed.tools as? ToolSurfaceRules, original.agentId)
            val again = build(rebound, direct)
            again.onEnd?.ended()
            val routed = first.routingFields.mapNotNull { field -> first.requestBody[field]?.let { field to it } }
            // Whether the request sent runs in code mode is the edited request's to say, with its wrapper.
            val tools = first.meta.tools.copy(codeMode = again.meta.tools.codeMode)
            return first.copy(
                requestBody = JsonObject(again.requestBody + routed),
                meta = first.meta.copy(tools = tools),
                roundInterceptor = again.roundInterceptor,
            )
        }

        private fun build(parsed: AnthropicTurnBody, construct: AdmittedTurnBuilder): BuiltTurn {
            val effective = deps.seams.session.compactionTail.resolve(
                compact,
                provider.catalog.stripSuffixes(parsed.typed.model),
                sessionId,
            )
            // Claude Code's auto-mode reviews and side requests go upstream without the head's prompts.
            // A verified main conversation can have all tools disabled. Keep its standing prompts.
            val inferSide = compact || intent?.main != true
            val aside = review.recognized(parsed.typed, perf) ||
                (inferSide && side.recognized(parsed.typed, client, perf))
            val base = construct(parsed, compact, sessionId)
            return endingOnFailure(base) {
                val withTail = tailed(base, effective, compact)
                // AFTER the tail, so the compaction request hash and its applied check keep reading the
                // provider body BEFORE any tail — a retry must still match its recording byte for byte.
                if (aside) {
                    withTail
                } else {
                    prompts.applySlotPrompt(prompts.applySystemPrompt(withTail, sessionId, perf), sessionId, perf)
                }
            }
        }
    }

    /** What [turn] holds (BuiltTurn.onEnd) ends here unless [block] hands the turn on — a build
     *  that throws between the provider and the drive must not keep a slot leased forever. */
    inline fun <T> endingOnFailure(turn: BuiltTurn, block: () -> T): T {
        var handedOn = false
        try {
            return block().also { handedOn = true }
        } finally {
            if (!handedOn) turn.onEnd?.ended()
        }
    }

    /** [base] with the compaction tail placed, and the compaction meta that says whether it was. */
    private fun tailed(base: BuiltTurn, effective: EffectiveCompactionInstructions?, compact: Boolean): BuiltTurn {
        val tailed = effective?.tailText?.let { provider.withCompactionTail(base, it) } ?: base
        // A dialect that cannot place the tail (no user text to extend) returns the request as it
        // was: the meta then says so instead of claiming instructions the wire never carried.
        val applied = effective?.tailText == null || tailed.requestBody != base.requestBody
        // V4-166: without the routing fields (id_slot), so a retry routed to another slot still matches.
        val hash = if (compact) {
            replay.bodyHash(JsonObject(base.requestBody - base.routingFields))
        } else {
            null
        }
        return effective?.let { eff ->
            tailed.copy(
                meta = tailed.meta.copy(
                    compaction = TurnCompaction(
                        instructions = if (applied) eff.text else null,
                        source = if (applied) eff.source else "${eff.source} (not applied)",
                        requestHash = hash,
                    ),
                ),
            )
        } ?: tailed.copy(meta = tailed.meta.copy(compaction = tailed.meta.compaction.copy(requestHash = hash)))
    }
}

/** What the harness reads of one request, and how a request it edits is built for the turn's provider: null where the
 *  provider sends Messages. */
internal data class HarnessAsked(
    val request: HarnessRequest,
    val rebuild: ProviderTurnBuild.Turn? = null,
    val ownsThread: Boolean = true,
)
