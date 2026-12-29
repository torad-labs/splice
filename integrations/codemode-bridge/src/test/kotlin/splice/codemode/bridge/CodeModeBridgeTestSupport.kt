package splice.codemode.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.state.lease.CodeModeCellLease
import splice.codemode.bridge.state.lease.CodeModeOwnerExit
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.codemode.bridge.stream.CodeModeUpstreamPost
import splice.codemode.bridge.stream.CodeModeUpstreamPosts
import splice.core.index.WireBlockIndex
import splice.core.parse.AnthropicParse
import splice.core.reasoning.ReasoningReplay
import splice.core.turn.GatewayCustomCall
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ResponseShape
import splice.core.turn.RoundHandoffs
import splice.core.turn.RoundText
import splice.core.turn.TurnMeta
import splice.core.turn.TurnOutcome
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.Usage
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.provider.codex.CodexQuirks
import splice.upstream.BuiltTurn
import splice.upstream.InterceptedRoundPost
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep
import splice.upstream.sse.WireSink
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** the models the backend's catalog marks `tool_mode = "code_mode_only"`, which is what runs code mode
 *  in production; the suites below that arm a turn on one of these hand the builder the same port. */
internal val backendCodeModeOnly: CodeModeOnlyModels = CodeModeOnlyModels {
    listOf("gpt-6-astra", "gpt-6-sol", "gpt-6-luna", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna")
}

/** The turn outcome of a round that ran to one; a round that ended instead fails the test by its ending. */
internal fun RoundResult.turn(): TurnOutcome = when (this) {
    is RoundResult.Outcome -> outcome
    is RoundResult.Ended -> error("the round ended instead of producing an outcome: $ending")
}

/** Whether [actual] is [expected] itself, or the copy coroutine stack-trace recovery makes of it crossing a context. */
internal fun sameFailure(expected: Throwable, actual: Throwable?): Boolean =
    actual === expected || actual?.cause === expected

internal const val BASE_REQUEST: String = """{"input":[{"role":"developer","content":"s"}]}"""

private val TERMINATED_HEADER = Regex("^Script terminated\nWall time \\d+\\.\\d seconds\nOutput:\n")

/** an interruption's evidence JSON under codex's "Script terminated" exec header. */
internal fun terminatedEvidence(output: String): JsonObject {
    val header = checkNotNull(TERMINATED_HEADER.find(output)) { "not a terminated exec output: ${output.take(80)}" }
    return Json.parseToJsonElement(output.substring(header.range.last + 1)).jsonObject
}

/** The Responses items a client's history is written with, for a suite to import by name. */
internal object CodeModeWireItems {
    fun body(items: List<String>): String = """{"input":[${items.joinToString(",")}]}"""

    fun user(text: String): String = """{"role":"user","content":"$text"}"""

    fun read(id: String): String = """{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"}"""

    fun output(id: String, text: String): String =
        """{"type":"function_call_output","call_id":"$id","output":"$text"}"""

    fun item(text: String): JsonElement = Json.parseToJsonElement(text)

    /** The items of the request [body] that are the client's own, as the history codec reads them. */
    fun logical(body: String): List<JsonElement> {
        val codec = CodexCodeModeHistoryCodec(Json)
        val input = checkNotNull(codec.root(body)).second
        return codec.conversation(codec.projection.project(input)).body.logicalItems
    }

    /** The client's Read call [id] and the "result" it answered with. */
    fun callback(id: String): List<JsonElement> = listOf(item(read(id)), item(output(id, "result")))

    /** The request [body] with [item] added after its input. */
    fun appended(body: String, item: JsonElement): String {
        val root = Json.parseToJsonElement(body).jsonObject
        return JsonObject(root + ("input" to JsonArray(root.getValue("input").jsonArray + item))).toString()
    }

    /** GPT's reasoning item [id], with encrypted content of its own, as an outcome hands it over. */
    fun reasoningEnvelope(id: String): String = checkNotNull(
        ReasoningReplay.encodeReasoningEnvelope(
            buildJsonObject {
                put("type", "reasoning")
                put("id", id)
                put("encrypted_content", "e-$id")
            },
        ),
    )
}

abstract class CodeModeBridgeTestSupport {
    @TempDir
    protected lateinit var tempDir: Path

    /** Every line the bridge logged through its head-scoped sink, across every bridge built here. A start reads
     *  journals on several threads, and each logs the file it could not read: the list takes lines from all of them. */
    protected val logLines: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    protected val deadSessions = mutableSetOf<String>()

    /** Sessions whose process was seen, and whether it has exited since. */
    protected val exitedSessions = mutableMapOf<String, Boolean>()

    /** The code-mode state [bridge] keeps: one file per conversation (V4-340). */
    protected val stateFiles by lazy { CodeModeStateFiles(tempDir.resolve("code-mode")) }

    /** [stateFiles]'s directory, and the single file an older daemon kept it in. */
    protected fun stateLocation() = CodeModeStateLocation(stateFiles.dir, tempDir.resolve("bridge.json"))

    /** [retention] holds the head's record count (V4-337's [CodeModeRetention.records]), eight unless a test sets it.
     *  [clock] stays fixed unless a time-sensitive test explicitly supplies [MutableClock]. */
    protected fun bridge(
        runtime: CodeModeRuntime,
        maxRounds: Int = 32,
        ttl: Duration = 24.hours,
        clock: Clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneId.of("UTC")),
        retention: CodeModeRetention = CodeModeRetention(records = 8),
    ) = CodexCodeModeBridge(
        CodeModeBridgeConfig(
            { runtime },
            stateLocation(),
            retention = retention.copy(ttl = ttl),
            bounds = CodeModeScriptBounds(maxRounds = maxRounds),
            clock = clock,
            log = LogSink { logLines += it },
            cellLease = CodeModeCellLease(
                sessionAlive = object : CodeModeSessionAlive {
                    override fun invoke(sessionId: String): Boolean? = false.takeIf { sessionId in deadSessions }

                    override fun owner(sessionId: String): CodeModeOwnerExit? =
                        CodeModeOwnerExit { exitedSessions.getValue(sessionId) }.takeIf { sessionId in exitedSessions }
                },
                clock = ElapsedClock(clock::millis),
            ),
        ),
    )

    /** A bridge whose one script asks the client for a Read, then completes. */
    protected fun oneReadBridge() = bridge(
        QueuedRuntime(
            ArrayDeque(
                listOf(
                    ArrayDeque(
                        listOf(CodeModeStep.Calls(listOf(call("first", "Read"))), CodeModeStep.Completed("first")),
                    ),
                ),
            ),
        ),
    )

    /** The bridge's interceptor through the entry the head uses for a round it holds as a tree. */
    protected fun treeEntry(manager: CodexCodeModeBridge): RoundBodyInterceptor =
        manager.interceptor(turn(), disableParallel = false) as RoundBodyInterceptor

    /** Exercise this conversation's history lookup without advancing or resolving its parked script. */
    protected fun sweepOwnHistory(manager: CodexCodeModeBridge) {
        val key = stateFiles.records().first().getValue("key").jsonPrimitive.content
        manager.registry.recordsFor(key)
    }

    /** Exercise the capacity backstop rather than killing a request's own retained cell on lookup. */
    protected fun reapIdleCell(manager: CodexCodeModeBridge) {
        manager.registry.evictIdleCell()
    }

    /** The dialect's tool_result image renderer with codex's own quirks — the one production uses. */
    protected fun media() = ResponsesToolResultMedia(CodexQuirks().defaultQuirks())

    /** The renderer of a provider whose endpoint has no input_file. */
    protected fun mediaWithoutFiles() = CodexQuirks().defaultQuirks().let { quirks ->
        ResponsesToolResultMedia(quirks.copy(request = quirks.request.copy(supportsInputFiles = false)))
    }

    protected fun built(model: String, lite: Boolean): BuiltTurn {
        val prefix = if (lite) {
            """{"input":[{"type":"additional_tools","role":"developer",""" +
                """"tools":[{"type":"function","name":"Read"}]},{"role":"developer","content":""}]}"""
        } else {
            """{"input":[],"tools":[{"type":"function","name":"Read"}]}"""
        }
        return BuiltTurn(
            Json.parseToJsonElement(prefix).jsonObject,
            TurnMeta(
                false,
                reasoning = TurnReasoning(
                    showReasoning = ReasoningDisplay.OFF,
                    effort = "high",
                    summary = null,
                    budgetTokens = null,
                ),
                route = TurnRoute(stream = true, originalModel = model, upstreamModel = model, clientMaxTokens = 100),
            ),
        )
    }

    protected fun toolBody() = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
            """"messages":[{"role":"user","content":"hi"}]}""",
    )

    protected fun toollessBody() = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"messages":[{"role":"user","content":"hi"}]}""",
    )

    protected fun namedChoiceBody() = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
            """"tool_choice":{"type":"tool","name":"Read"},""" +
            """"messages":[{"role":"user","content":"hi"}]}""",
    )

    protected fun nonTextResultBody() = imageResultBody(DARK_PNG)

    /** V4-179: an image the renderer cannot map (empty payload) — omitted, with DR-164's reason. */
    protected fun unreadableResultBody() = imageResultBody("")

    private fun imageResultBody(data: String) = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
            """"messages":[{"role":"user","content":[{"type":"tool_result",""" +
            """"tool_use_id":"toolu_splice_test","content":[{"type":"image",""" +
            """"source":{"type":"base64","media_type":"image/png","data":"$data"}}]}]}]}""",
    )

    /** V4-114 / V4-178: a bridge tool result whose content is text AND then an image.
     *  CodexCodeModeTurnBuilder.toolResults must never quietly keep the text half —
     *  `filterIsInstance<TextBlock>()` is the silent-drop shape; since V4-178 the image is kept as
     *  an announced marker in its place rather than refused (the refusal wedged a live session). */
    protected fun mixedResultBody() = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
            """"messages":[{"role":"user","content":[{"type":"tool_result",""" +
            """"tool_use_id":"toolu_splice_test","content":[{"type":"text","text":"ok"},""" +
            """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"${DARK_PNG}"}}]}]}]}""",
    )

    protected fun documentResultBody() = parseBody(
        """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
            """"messages":[{"role":"user","content":[{"type":"tool_result",""" +
            """"tool_use_id":"toolu_splice_test","content":[{"type":"document",""" +
            """"source":{"type":"base64","media_type":"application/pdf","data":"AAAA"}}]}]}]}""",
    )

    protected fun turn(
        resultId: String? = null,
        result: String = "",
        sessionId: String = "session-a",
        results: List<CodeModeResult>? = null,
        model: String = "gpt-6-astra",
    ) = CodexCodeModeBridge.Turn(
        sessionId = sessionId,
        conversationKey = "splice-first-message",
        model = model,
        tools = setOf("Read", "Edit"),
        toolResults = results ?: resultId?.let { listOf(CodeModeResult(it, result)) }.orEmpty(),
    )

    protected fun outer(
        callId: String = "outer-call",
        source: String = "source",
        name: String = CODE_MODE_TOOL_NAME,
    ) = GatewayCustomCall(
        callId = callId,
        name = name,
        input = source,
        raw = Json.parseToJsonElement(
            """{"type":"custom_tool_call","call_id":"$callId","name":"$name","input":"$source"}""",
        ).jsonObject,
    )

    protected fun outerOutcome(callId: String = "outer-call", name: String = CODE_MODE_TOOL_NAME): TurnOutcome.Success =
        outerOutcome(outer(callId, name = name))

    /** A round that ended in [call] exactly as GPT wrote it, an exec or a wait. */
    protected fun outerOutcome(call: GatewayCustomCall): TurnOutcome.Success = TurnOutcome.Success(
        false,
        false,
        Usage(),
        handoffs = RoundHandoffs(customCalls = listOf(call)),
    )

    /** The model says [preface], then calls [call]. */
    protected fun prefacedOutcome(preface: String, call: GatewayCustomCall) = TurnOutcome.Success(
        hasToolUse = false,
        incomplete = false,
        usage = Usage(),
        text = RoundText(bodyText = preface, emittedText = true),
        handoffs = RoundHandoffs(customCalls = listOf(call)),
    )

    protected fun completedOutcome() = TurnOutcome.Success(
        false,
        false,
        Usage(),
        shape = ResponseShape(messageClosed = true),
    )

    /** A request held as text, as code mode reads it: parsed once. */
    internal fun codeModeBody(text: String): CodeModeBody =
        CodexCodeModeWire(Json, LogSink {}).body(RoundBody.Text(text))

    /** The post code mode is handed for [post], chosen as the interceptor chooses it. */
    internal fun upstreamPost(post: InterceptedRoundPost): CodeModeUpstreamPost =
        CodeModeUpstreamPosts.of(post, CodexCodeModeWire(Json, LogSink {}))

    protected fun requestWithCall(id: String) =
        """{"input":[{"role":"developer","content":"s"},""" +
            """{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"}]}"""

    protected fun requestWithResult(id: String, output: String) =
        """{"input":[{"role":"developer","content":"s"},""" +
            """{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"$id","output":"$output"}]}"""

    protected fun requestWithTwoResults(first: String, second: String) =
        """{"input":[{"role":"developer","content":"s"},""" +
            """{"type":"function_call","call_id":"$first","name":"Read","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"$first","output":"A"},""" +
            """{"type":"function_call","call_id":"$second","name":"Edit","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"$second","output":"B"}]}"""

    protected fun requestWithSiblingBeforeResult(id: String, sibling: String) =
        """{"input":[{"role":"developer","content":"s"},""" +
            """{"role":"user","content":"$sibling"},""" +
            """{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"$id","output":"A"}]}"""

    protected fun call(id: String, name: String, arg: Pair<String, String>? = null) = CodeModeCall(
        id,
        name,
        buildJsonObject { arg?.let { put(it.first, it.second) } },
    )

    protected class BlockingRuntime : CodeModeRuntime {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<CodeModeCell>()
        var cell: ScriptedCell? = null

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            started.complete(Unit)
            return release.await()
        }

        override fun close() = Unit
    }

    protected class QueuedRuntime(private val queued: ArrayDeque<ArrayDeque<CodeModeStep>>) : CodeModeRuntime {
        val sources = mutableListOf<String>()
        val cells = mutableListOf<ScriptedCell>()
        val starts: Int get() = sources.size

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            sources += source
            return ScriptedCell(queued.removeFirst()).also(cells::add)
        }

        override fun close() = Unit
    }

    protected class ScriptedRuntime(steps: ArrayDeque<CodeModeStep>) : CodeModeRuntime {
        val cell = ScriptedCell(steps)
        var starts = 0

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            starts++
            return cell
        }

        override fun close() = Unit
    }

    /** The steps of a script that asks for one Read, then finishes with "done". */
    protected fun readSteps(): ArrayDeque<CodeModeStep> =
        ArrayDeque(listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done")))

    protected fun readThenDone() = ScriptedRuntime(readSteps())

    protected class ScriptedCell(private val steps: ArrayDeque<CodeModeStep>) : CodeModeCell {
        var advances = 0
        var closed = false
        val results = mutableListOf<List<CodeModeResult>>()

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
            advances++
            this.results += results
            return steps.removeFirst()
        }

        override fun close() {
            closed = true
        }
    }

    class MutableClock(var now: Long) : Clock() {
        override fun instant(): Instant = Instant.ofEpochMilli(now)
        override fun withZone(zone: ZoneId): Clock = this
        override fun getZone(): ZoneId = ZoneId.of("UTC")
    }

    protected data class SeenTool(
        val id: String,
        val name: String,
        val args: StringBuilder = StringBuilder(),
    )

    protected class RecordingSink : WireSink {
        val tools = mutableListOf<SeenTool>()
        override suspend fun openText() = WireBlockIndex(0)
        override suspend fun openThinking() = WireBlockIndex(0)

        override suspend fun openTool(id: String, name: String): WireBlockIndex {
            tools += SeenTool(id, name)
            return WireBlockIndex(tools.lastIndex)
        }

        override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
        override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) = Unit

        override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) {
            tools[index.value].args.append(partialJson)
        }

        override suspend fun closeBlock(index: WireBlockIndex) = Unit
        override suspend fun closeAll() = Unit
        override suspend fun addTextBlock(text: String) = Unit
        override suspend fun addRedactedThinking(data: String) = Unit
    }

    private fun parseBody(value: String) = AnthropicParse.parseAnthropicBody(value)
}
