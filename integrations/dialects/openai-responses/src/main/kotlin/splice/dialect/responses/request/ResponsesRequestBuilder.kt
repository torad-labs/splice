// PORT-OF: server/src/codex/translate-request.mjs + grok/translate-request.mjs @ pre-public-port-baseline —
// ONE Responses request builder parameterized by Quirks (the two Node files are ~90% identical;
// the v29 lesson: copies drift). Invariants:
//   - PURE: {req, meta} from (body, opts); never mutates the body (meta replaced v29's
//     body.__claudex* magic props);
//   - full fidelity on normal turns: never shrink input, never swap the model;
//   - COMPACT turns are built EXACTLY like any other turn (2026-09-05, operator law): same
//     instructions, same tools and partition, same history rendering, same lite shape, same
//     reasoning items, same model, same effort. The backend's prompt cache is an exact-prefix
//     match, and every compact-only reshaping this builder used to do (directive appended to
//     instructions, tools stripped, tool results folded to user text, images dropped, lite off,
//     cached reasoning not reinjected) moved the prefix from token zero — so every compaction,
//     the most expensive turn class there is, read the whole transcript cold (perf rows: compact
//     cached_tokens=0 on every model). `opts.compact` is therefore NOT consulted here; it only
//     reaches TurnMeta for the response side (watchdog budget, empty-compaction gate, telemetry).
//   - images ride as input_image and documents as input_file where the backend supports them;
//     mixed function outputs use ordered public content parts where supported, with profile-specific
//     fallbacks for endpoints that only accept text;
//   - requesting encrypted output is independent of replaying prior reasoning in the input;
//   - cache key: first-message-hash 'splice-<sha256(first user text)[:32]>' (codex — stable
//     across per-turn system-reminder drift) or session-id 'claude-grok:<sid>' (grok);
//   - effort precedence (v27): explicit body fields > /effort picker (thinking.budget_tokens)
//     > config/env fallback > high; visibility floor when showReasoning != off never RAISES
//     a deliberate none pick; it floors minimal -> low and folds summary to detailed;
//   - spark rejects reasoning.summary (openai/codex#31846) — omitted via quirk regex;
//   - gpt-5.4-mini caps effort at xhigh — the backend 400s effort=max, clamped via quirk regex;
//   - max_tokens maps to the public output limit when the endpoint profile enables it. A provider's
//     non-enforcement policy and limitations remain explicit rather than a dialect-wide default.

package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.client.AgentConversationKey
import splice.core.reasoning.ReasoningHistory
import splice.core.turn.ToolSurfaceRules
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.turn.TurnToolSurface
import splice.core.wire.AnthropicRequest
import splice.core.wire.ToolDefinition
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesToolChanges
import splice.dialect.responses.admission.ResponsesRequestControls
import splice.dialect.responses.reasoning.ResponsesReasoningKnobs
import splice.dialect.responses.tools.HistoryTools
import splice.dialect.responses.tools.ResponsesToolPlan
import splice.dialect.responses.tools.TOOL_CALLER_NAME
import splice.dialect.responses.tools.ToolCaller
import splice.upstream.ToolNameShortener
import splice.upstream.ToolSearchWire

internal class ResponsesRequestBuilder(
    private val quirks: ResponsesQuirks,
    private val toolNames: ToolNameShortener = ToolNameShortener(),
) {

    private val toolPlan = ResponsesToolPlan(quirks, toolNames)
    private val knobs = ResponsesReasoningKnobs(quirks)
    private val ids = ResponsesStableIds()
    private val assembler = ResponsesRequestAssembler(quirks, toolNames)
    private val priorReasoning = ResponsesPriorReasoning()
    private val pairing = ResponsesCallPairing()
    private val messages = ResponsesMessageFragments(quirks, toolNames)
    private val controls = ResponsesRequestControls(quirks)
    private val caller = ToolCaller()

    public fun build(
        body: AnthropicRequest,
        raw: JsonObject,
        opts: BuildOptions,
        availability: ResponsesDynamicToolChanges.Availability? = null,
        policy: ToolSurfaceRules? = body.tools as? ToolSurfaceRules,
    ): BuiltRequest {
        val output = ResponsesOutputSchema.plan(body, raw, quirks.tools.outputSchema)
        val rawControls = controls.wire(raw)
        val wireBody = ResponsesOutputSchema.wireBody(body, output.format)
        val forcedSchema = output.format != null && ResponsesSchemaTool().forced(body)
        val tools = directTools(body, wireBody, forcedSchema, availability, policy)
        val surfaceBody = surface(wireBody, tools.offered, tools.listed)
        val partition = toolPlan.partition(surfaceBody, tools.searchOptions(opts, policy))
        val historyTools = HistoryTools(
            declareByName = toolPlan.declarationCandidates(surfaceBody, partition),
            listed = tools.listed,
            policy = policy,
        )
        val reasoning = knobs.resolve(body, raw, opts)
        val walked = messages.walk(body, raw, opts, historyTools, reasoning)
        // replay_reasoning=false: the gateway cache must not put an earlier turn's reasoning back, and the current
        // turn keeps its own. A compaction is built exactly like a turn, so it follows the same rule.
        val replayed = if (opts.handoff.replay.v) {
            walked.items
        } else {
            JsonArray(priorReasoning.withoutPriorTurns(walked.items))
        }
        // The backend refuses a call without its result, and the model would read a reasoning item twice: every call
        // goes out once with one result after it, and each reasoning item once, as Codex sends its history.
        val input = pairing.pair(replayed)
        val instructions = body.system.orEmpty().ifEmpty { DEFAULT_INSTRUCTIONS }

        val conversationKey = ids.stablePromptCacheKey(body)
        val parts = RequestParts(
            input = input,
            instructions = instructions,
            reasoning = reasoning,
            tools = RequestToolSurface(
                partition = partition,
                currentAllowedTools = tools.allowed,
            ),
            conversationKey = conversationKey,
            output = output,
            controls = rawControls,
        )
        val built = assembler.buildRequestObject(surfaceBody, opts, parts)
        return BuiltRequest(built.req, turnMeta(body, opts, parts, built, walked.history), built.toolSearch)
    }

    private data class DirectTools(
        val offered: List<ToolDefinition>,
        val listed: List<ToolDefinition>? = null,
        val allowed: List<String>? = null,
    ) {
        // No synthetic search declaration, history injection or executor when search is denied.
        // Even when stripping is off, never index denied declarations for local discovery.
        fun searchOptions(opts: BuildOptions, policy: ToolSurfaceRules?): BuildOptions {
            if (policy == null) return opts
            val allowed = policy.isToolAllowed(ToolSearchWire.TOOL_SEARCH_NAME) && offered.all {
                policy.isToolAllowed(it.name)
            }
            return if (allowed) opts else opts.copy(toolSurfaceOpen = false)
        }
    }

    /** A schema-only turn can strip the wire tools, but the caller's history still uses the original list.
     *  Only inline and current-list profiles need to walk the tool changes to build the direct surface. */
    private fun directTools(
        body: AnthropicRequest,
        wireBody: AnthropicRequest,
        forcedSchema: Boolean,
        availability: ResponsesDynamicToolChanges.Availability?,
        policy: ToolSurfaceRules?,
    ): DirectTools = when (changes(policy)) {
        ResponsesToolChanges.THROUGH_CALLER -> {
            val listed = ResponsesDynamicToolChanges.initiallyAvailable(body.tools) + caller.definition
            DirectTools(if (forcedSchema) emptyList() else listed, listed = listed)
        }
        ResponsesToolChanges.INLINE -> {
            val tools = availabilityFor(body, wireBody, availability, policy)
            // The history still declares each tool the conversation added, so a schema-only turn allows none of them.
            val callable = if (forcedSchema) emptyList() else tools.currentNames
            DirectTools(tools.initiallyAvailable, allowed = callable.takeIf { tools.requiresRestriction })
        }
        ResponsesToolChanges.LISTED -> DirectTools(
            if (forcedSchema) emptyList() else availabilityFor(body, wireBody, availability, policy).currentDefinitions,
        )
    }

    private fun changes(policy: ToolSurfaceRules?): ResponsesToolChanges {
        val mode = quirks.tools.toolChanges
        return if (mode == ResponsesToolChanges.THROUGH_CALLER && policy?.isToolAllowed(TOOL_CALLER_NAME) == false) {
            ResponsesToolChanges.LISTED
        } else {
            mode
        }
    }

    /** Reuse the request-local availability when the wire body kept the caller's tools; recompute otherwise. */
    private fun availabilityFor(
        body: AnthropicRequest,
        wireBody: AnthropicRequest,
        availability: ResponsesDynamicToolChanges.Availability?,
        policy: ToolSurfaceRules?,
    ): ResponsesDynamicToolChanges.Availability = if (wireBody === body && availability != null) {
        availability
    } else {
        ResponsesDynamicToolChanges.availability(wireBody, policy)
    }

    /** The request as this head sends it: [wireBody] with the [tools] it lists. On a head with a caller ([listed]),
     *  a choice that forces a tool the list does not hold forces the caller, which is how the model calls that tool.
     *  The backend would refuse a choice of a function it was not sent. */
    private fun surface(
        wireBody: AnthropicRequest,
        tools: List<ToolDefinition>,
        listed: List<ToolDefinition>?,
    ): AnthropicRequest {
        val forced = wireBody.toolChoice?.takeIf { listed != null && it.type == CHOICE_OF_ONE_TOOL }
        val unlisted = forced != null && tools.none { it.name == forced.name }
        return wireBody.copy(
            tools = tools,
            toolChoice = if (unlisted) forced.copy(name = TOOL_CALLER_NAME) else wireBody.toolChoice,
        )
    }

    private fun turnMeta(
        body: AnthropicRequest,
        opts: BuildOptions,
        parts: RequestParts,
        built: BuiltBody,
        history: ReasoningHistory,
    ): TurnMeta {
        return TurnMeta(
            compact = opts.compact,
            reasoning = TurnReasoning(
                showReasoning = opts.reasoning.display,
                effort = parts.reasoning.effort ?: "disabled",
                summary = parts.reasoning.sentSummary ?: "none",
                budgetTokens = body.thinking?.budgetTokens,
            ),
            route = TurnRoute(
                stream = body.stream,
                originalModel = opts.models.original,
                upstreamModel = opts.models.upstream,
                clientMaxTokens = body.maxTokens?.takeIf { it > 0 },
                stopSequences = parts.controls.stopSequences,
            ),
            scope = TurnScope(
                // The reasoning cache's conversation scope — the SAME derivation the provider's
                // lookup closure uses, so capture (which only sees TurnMeta) and injection agree.
                conversationKey = parts.conversationKey?.let { AgentConversationKey.of(it, opts.agentId) },
                sessionId = opts.sessionId,
                reasoningHistory = history,
                reasoningStorageKey = ids.reasoningStorageKey(body)?.let { AgentConversationKey.of(it, opts.agentId) },
                upstreamConversationKey = parts.conversationKey,
                // summaryParts is NOT passed: TurnScope's default constructs the turn's one instance.
                // Every continuation round reuses this meta object (continuationRequest bypasses
                // build()), so the dedup state it carries is genuinely turn-scoped.
            ),
            tools = toolSurface(built, body, parts.output),
        )
    }

    private fun toolSurface(built: BuiltBody, body: AnthropicRequest, output: ResponsesOutputPlan): TurnToolSurface =
        TurnToolSurface(
            eager = built.toolsEager,
            deferred = built.toolsDeferred,
            outputToolName = output.format?.let { ResponsesOutputSchema.toolName(body) },
            answerSchema = output.answerSchema,
        )
}

private const val DEFAULT_INSTRUCTIONS = "You are a helpful assistant."

/** Claude Code's tool choice that forces one named tool. */
private const val CHOICE_OF_ONE_TOOL = "tool"
