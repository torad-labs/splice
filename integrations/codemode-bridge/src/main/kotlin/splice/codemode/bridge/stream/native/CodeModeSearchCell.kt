package splice.codemode.bridge.stream.native

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.codemode.bridge.CLIENT_SEARCH_TOOL
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.FIELD_TOOLS
import splice.codemode.bridge.ToolQuery
import splice.codemode.bridge.catalog.CodeModeCatalogMessages
import splice.codemode.bridge.stream.arguments.CodeModeSearchArguments
import splice.core.util.JsonWire
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeFoundTool
import splice.upstream.codemode.CodeModeInvocationAction
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeRankedSearch
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.CodeModeToolSearch
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.search.CodeModeSearchCorpus
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/** Codex's ranked search, for the tools GPT's manual leaves out. Those the client has sent are ranked here; a client that
 *  holds some back is asked for its own matches too, since a search of the known ones alone cannot tell that one is
 *  missing. Freeform strings cross the Anthropic tool boundary in its input object field. */
internal class CodeModeSearchCell(private val delegate: NativeCodeModeCell, turn: CodexCodeModeBridge.Turn) :
    NativeCodeModeCell {
    override val cellId: String get() = delegate.cellId
    private var search = catalog(turn)
    private var currentTurn = turn

    /** The known matches of each search whose answer is still due. The client's results arrive beside the reader. */
    private val asked = ConcurrentHashMap<String, CodeModeSearchMatches>()

    fun update(turn: CodexCodeModeBridge.Turn) {
        currentTurn = turn
        search = catalog(turn)
    }

    override suspend fun submitResults(results: List<CodeModeResult>) = delegate.submitResults(results.map(::joined))

    override suspend fun <T> withInvocationContext(id: String, action: CodeModeInvocationAction<T>): T =
        delegate.withInvocationContext(id, action)

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        submitResults(results)
        return observe(DEFAULT_SEARCH_OBSERVATION_MS)
    }

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep = observation { delegate.observe(yieldTimeMs) }

    override suspend fun observe(yieldTimeMs: BigInteger): CodeModeStep = observation { delegate.observe(yieldTimeMs) }

    private suspend fun observation(next: NativeSearchObservation): CodeModeStep {
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = next.next()
            if (step !is CodeModeStep.Calls) return step
            val (local, client) = step.calls.partition {
                it.name == CodeModeToolSearch.FUNCTION_NAME || unrepresentable(it)
            }
            val answers = local.map { call -> call to delegate.withInvocationContext(call.id) { answer(call) } }
            val (shared, ready) = answers.partition { (_, answer) ->
                !answer.isError && CLIENT_SEARCH_TOOL in currentTurn.tools
            }
            if (ready.isNotEmpty()) submitResults(ready.map { (_, answer) -> answer })
            val exposed = client.map(::carried) + shared.map { (call, _) -> clientSearch(call) }
            if (exposed.isNotEmpty() || local.isEmpty()) return step.copy(calls = exposed)
        }
    }

    private fun carried(call: CodeModeCall): CodeModeCall = if (call.kind == CodeModeManual.Kind.FREEFORM) {
        call.copy(arguments = JsonObject(mapOf("input" to checkNotNull(call.rawInput))))
    } else {
        call
    }

    private fun clientSearch(call: CodeModeCall): CodeModeCall =
        CodeModeCall(call.id, CLIENT_SEARCH_TOOL, asked.getValue(call.id).forClient())

    /** A search's answer, with the matches [result] brings from the client beside the known ones. A client that refused
     *  the search, or has none, brings nothing. */
    private fun joined(result: CodeModeResult): CodeModeResult {
        val matches = asked.remove(result.id) ?: return result
        val answer = presentation(matches.with(result.loaded))
        return CodeModeResult(result.id, JsonWire.string(answer), payload = answer)
    }

    override suspend fun terminate(): CodeModeStep = delegate.terminate()
    override suspend fun yieldObservation() = delegate.yieldObservation()
    override fun close() = delegate.close()

    /** Ranks the known tools for [call]. Its answer says nothing until they are [joined] with the client's. */
    private fun answer(call: CodeModeCall): CodeModeResult = try {
        require(!unrepresentable(call)) {
            val expected = if (call.kind == CodeModeManual.Kind.FREEFORM) {
                "a string input"
            } else {
                "a JSON object for arguments"
            }
            "tool `${call.name}` expects $expected"
        }
        val index = requireNotNull(search) { "unknown tool `${CodeModeToolSearch.FUNCTION_NAME}`" }
        asked[call.id] = known(index, CodeModeSearchArguments.validate(call.arguments))
        CodeModeResult(call.id, "")
    } catch (error: IllegalArgumentException) {
        CodeModeResult(call.id, error.message.orEmpty(), isError = true)
    }

    private fun known(index: CodeModeRankedSearch, arguments: JsonObject): CodeModeSearchMatches {
        val query = ToolQuery(index.query(arguments))
        val limit = index.limit(arguments)
        // Codex's index ranks words, and holds few of the ways to write a tool's name.
        val named = index.tools.filter { query.closeness(it) != ToolQuery.Closeness.NONE }
        return CodeModeSearchMatches(query, limit, (index.matches(query.written) + named).distinct())
    }

    private fun unrepresentable(call: CodeModeCall): Boolean {
        val input = call.rawInput
        return when (call.kind) {
            CodeModeManual.Kind.FUNCTION -> input != null && input !is JsonObject
            CodeModeManual.Kind.FREEFORM -> input !is JsonPrimitive || !input.isString
        }
    }

    private fun presentation(tools: List<CodeModeFoundTool>): JsonObject {
        val prefixes = CodeModeCatalogMessages(currentTurn.toolPolicy.modelMessages)
            .namespacePrefixes(currentTurn.toolDefinitions)
        val definitions = currentTurn.toolDefinitions.associateBy { CodeModeManual.identifier(it.codeModeName) }
        return buildJsonObject {
            putJsonArray(FIELD_TOOLS) {
                for (tool in tools) {
                    val decorated = definitions[tool.identifier]
                        ?.let { prefixes.codeMode(listOf(it.copy(description = tool.description))).single() }
                    addJsonObject {
                        put("name", tool.identifier)
                        put("description", decorated?.description ?: tool.description)
                    }
                }
            }
        }
    }

    private fun catalog(turn: CodexCodeModeBridge.Turn): CodeModeRankedSearch? {
        if (turn.toolDefinitions.none { it.codeModeName == CodeModeToolSearch.FUNCTION_NAME }) return null
        val deferred = turn.toolDefinitions.filter { it.codeModeName in turn.toolPolicy.deferredNames }
        return CodeModeRankedSearch(
            CodeModeSearchCorpus.entries(deferred, turn.catalog.mcpSearch),
            turn.tools,
            turn.toolPolicy.toolDescriptionFirst,
        )
    }
}

// why: Codex 0.179's code-mode yield defaults, DEFAULT_EXEC_YIELD_TIME_MS and DEFAULT_WAIT_YIELD_TIME_MS
// in code-mode-protocol/src/runtime.rs, are both 10_000 ms.
private const val DEFAULT_SEARCH_OBSERVATION_MS = 10_000L
