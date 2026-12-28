// NEW: arms code mode only for eligible Codex Responses-lite turns and extracts owned results.
package splice.codemode.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.branch.CodeModeClearedCandidates
import splice.codemode.bridge.callbacks.CodeModeClientResults
import splice.codemode.bridge.catalog.CodeModeCatalogMessages
import splice.codemode.bridge.clientscripts.ClientScriptCalls
import splice.codemode.bridge.request.CodeModePreparedSurface
import splice.core.client.AgentConversationKey
import splice.core.model.ModelTierSuffix
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ToolSurfaceRules
import splice.core.util.JsonScalars
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.dialect.responses.request.ResponsesSchemaTool
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.upstream.BuiltTurn
import splice.upstream.RoundInterceptor
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.availability.CodeModeToolMode

/** [media] is the dialect's own tool_result image renderer (V4-179): the bridge renders a result's
 *  follow-ups ONCE with the same policy the ordinary path applies, persists them on the record and
 *  replays them from there — so what the model sees for a screenshot inside a script is exactly
 *  what it would see for one outside it, and in the same place. */
internal class CodexCodeModeTurnBuilder(
    private val bridge: CodexCodeModeBridge?,
    media: ResponsesToolResultMedia,
    models: Collection<String>? = null,
    private val codeModeOnly: CodeModeOnlyModels = NoCodeModeOnlyModels,
    private val originalImageModels: CodeModeOriginalImageModels = NoCodeModeOriginalImageModels,
    private val settings: CodexCodeModeSettings = CodexCodeModeSettings(),
) {
    private val catalogs = splice.codemode.bridge.catalog.CodeModeTurnCatalogs(settings, originalImageModels)
    private val operatorModels: Set<String> = CodexCodeModeModels.normalize(models.orEmpty())
    private val results = CodeModeClientResults(media)
    private val scriptCalls = ClientScriptCalls()
    private val unscripted = UnscriptedTools()

    /** The bridge rides a compaction exactly as it rides a turn, so nothing that shapes the request may read the
     *  provider's compaction flag (see [eligible]). Only the choice of who answers it does ([clientScripts]). */
    fun prepare(
        body: AnthropicTurnBody,
        sessionId: String?,
        built: BuiltTurn,
        availability: ResponsesDynamicToolChanges.Availability? = null,
        policy: ToolSurfaceRules? = body.typed.tools as? ToolSurfaceRules,
    ): BuiltTurn {
        val manager = bridge ?: return built
        // 2026-12-20: the bridge keeps a conversation's cells under its client session, so a turn without one (an
        // API client calling the door with its own tools) takes its tools directly, as on
        // a head with code mode off. Requiring one here ended every such turn as a 529 "fault in splice".
        val session = sessionId?.takeIf(String::isNotBlank) ?: return built
        val available = availability ?: ResponsesDynamicToolChanges.availability(body.typed, policy)
        val resolved = unscripted.without(available)
        if (!eligible(body, built, resolved) || !CodeModePreparedSurface.permitted(policy, resolved.currentCatalog)) {
            return built
        }
        // A client whose own tool carries the bridge's tool name takes its tools directly too: the bridge cannot
        // present both under one name, and refusing the turn here ended it as a 529 "fault in splice" that no
        // re-send could mend.
        if (resolved.knownDefinitions.any { it.name == CODE_MODE_TOOL_NAME }) return built
        val cleared = CodeModeClearedCandidates.read(body)
        val loaded = CodeModeLoadedTools(body, resolved)
        val parked = results.blocks(body)
        val loads = scriptCalls.loads(body)
        val toolPolicy = catalogs.policy(body, built, resolved, requestedMode(built.meta.route.upstreamModel))
        val messages = CodeModeCatalogMessages(toolPolicy.modelMessages)
        val definitions = catalogs.definitions(body, built.requestBody, resolved)
        val turn = CodexCodeModeBridge.Turn(
            sessionId = session,
            conversationKey = built.meta.scope.conversationKey ?: AgentConversationKey.of("", body.agentId),
            model = built.meta.route.upstreamModel,
            tools = resolved.currentCatalog.map { it.name }.toSet(),
            toolResults = toolResults(body, loaded),
            rendering = CodeModeResultRendering(
                toolMedia(body).filterKeys { it !in cleared },
                legacyResults(body),
                cleared,
                loaded.byResult(parked),
                loads.associate { it.toolUseId to results.value(it, loaded).output },
            ),
            catalog = splice.codemode.bridge.catalog.CodeModeTurnCatalog(
                messages.functions(definitions),
                toolPolicy,
                loaded.descriptions(),
                manager.mcpSearch.entries(definitions).toMap(),
            ),
        )
        val scripts = if (scriptCalls.offered(body)) {
            val direct = available.currentNames.filter(unscripted::isDirect).toSet()
            clientScripts(manager, body, turn, built.meta.compact, direct)
        } else {
            null
        }
        return CodeModePreparedSurface.prepare(manager, body, built, turn, scripts)
    }

    /** What answers a turn whose scripts the client runs. */
    private fun clientScripts(
        manager: CodexCodeModeBridge,
        body: AnthropicTurnBody,
        turn: CodexCodeModeBridge.Turn,
        compact: Boolean,
        direct: Set<String>,
    ): RoundInterceptor {
        // A compaction must answer in text, and it drops the conversation the tools were found in.
        val load = if (compact) null else manager.clientScripts.load(scriptCalls.unread(body), turn, direct)
        return load ?: manager.clientInterceptor(turn, results)
    }

    // 2026-09-21 (cache law, QuirksConfig.compactEffort): a compaction is built EXACTLY like a turn.
    // This used to refuse compact turns, which dropped the splice_exec declaration and the guidance
    // paragraph from the compaction's request — the ONE byte-level difference from the turn before it
    // (traced 2026-09-21: prefix shared for 110 KB, the tools block, then diverged), so every
    // compaction on a 200k session re-read the whole transcript uncached (perf: cached_tokens=0 or
    // ~20k on every compact=true row, 98% on the turns around it) — 5% of a 5h budget per compaction.
    // The interceptor stays armed too: the summarizer's last message forbids tools; a cell the model
    // calls anyway takes the ordinary code-mode path (a completed local cell continues upstream, a
    // cell that reaches for client tools surfaces them as ordinary tool calls — astra, PR #169),
    // which is exactly what an ordinary tool call on a compaction already did before this change.
    private fun eligible(
        body: AnthropicTurnBody,
        built: BuiltTurn,
        availability: ResponsesDynamicToolChanges.Availability,
    ): Boolean {
        val choice = body.typed.toolChoice
        val choiceAllowsBridge = choice == null || (choice.name == null && choice.type in setOf("auto", "any"))
        // A sole schema tool forced by "any" is delivered as schema text, not a call to the runner.
        return availability.knownDefinitions.isNotEmpty() &&
            choiceAllowsBridge &&
            !ResponsesSchemaTool().forced(body.typed) &&
            runsCodeMode(built.meta.route.upstreamModel) &&
            isLiteRequest(built.requestBody)
    }

    /** The backend's flag is read now, each turn: see [CodeModeOnlyModels]. */
    private fun runsCodeMode(upstreamModel: String): Boolean =
        CodexCodeModeModels.eligible(upstreamModel, operatorModels) ||
            CodexCodeModeModels.eligible(upstreamModel, CodexCodeModeModels.normalize(codeModeOnly.ids()))

    private fun requestedMode(upstreamModel: String): CodeModeToolMode =
        if (CodexCodeModeModels.eligible(upstreamModel, CodexCodeModeModels.normalize(codeModeOnly.ids()))) {
            CodeModeToolMode.CODE_MODE_ONLY
        } else {
            CodeModeToolMode.CODE_MODE
        }

    private fun isLiteRequest(request: JsonObject): Boolean {
        val input = request[FIELD_INPUT] as? JsonArray ?: return false
        val first = input.firstOrNull() as? JsonObject ?: return false
        return when {
            request[FIELD_TOOLS] != null -> false
            JsonScalars.str(first, FIELD_TYPE) == TYPE_ADDITIONAL_TOOLS -> first[FIELD_TOOLS] is JsonArray
            // Source deferral can leave no initial direct declarations in an otherwise lite request.
            else -> JsonScalars.str(first, "role") == "developer" &&
                JsonScalars.str(request, "instructions").isNullOrEmpty()
        }
    }

    /** Internal, not private: V4-178 pins the marker on the parsed result, and the interceptor the
     *  turn rides in is an opaque lambda a test cannot look inside. */
    internal fun toolResults(
        body: AnthropicTurnBody,
        loaded: CodeModeLoadedTools = CodeModeLoadedTools(body),
    ): List<CodeModeResult> = results.read(body, loaded)

    /** V4-388: each client tool's `ALL_TOOLS` description as codex's augment_tool_definition writes it —
     *  with its TypeScript declaration, so a tool the manual defers still shows the cell its arguments. */
    internal fun descriptions(body: AnthropicTurnBody): Map<String, String> = CodeModeLoadedTools(body).descriptions()

    /** V4-179: each bridge result's follow-up items, rendered once here and nowhere else. */
    internal fun toolMedia(body: AnthropicTurnBody): Map<String, List<JsonElement>> =
        results.media(body)

    /** V4-179: the same results as the daemon before this row rendered them — for replay identity
     *  against a record that daemon persisted (CodexCodeModeValidation.conflicts), never for the model. */
    internal fun legacyResults(body: AnthropicTurnBody): List<CodeModeResult> = results.legacy(body)
}

/**
 * Which upstream models are offered the runner. A model runs code mode when the BACKEND marks it
 * `tool_mode = "code_mode_only"` (V4-388, V4-441: models trained on the one-`exec` surface, which run with
 * direct tools badly: 2026-09-28, 98% direct calls and 1.6% exec) OR the operator's TOML `code_mode_models`
 * names it. That list is an addition and the only way a model the backend hides from its list reaches
 * code mode (codex-auto-review). An optional `[Nk|Nm]` context suffix on the model id is ignored.
 */
internal object CodexCodeModeModels {
    fun normalize(models: Collection<String>): Set<String> =
        models.map { it.trim().lowercase() }.filter(String::isNotEmpty).toSet()

    fun eligible(upstreamModel: String, models: Set<String>): Boolean =
        ModelTierSuffix.strip(upstreamModel.trim().lowercase()) in models
}

private const val FIELD_INPUT = "input"
internal const val FIELD_TOOLS = "tools"
private const val FIELD_TYPE = "type"
internal const val TYPE_ADDITIONAL_TOOLS = "additional_tools"
