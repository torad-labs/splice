// NEW: Dec 24, 2026. A stream torn before the client saw anything of it is asked for again onto the same sink. What the
// torn attempt had written there (a non-stream answer collecting, a fold's held text) must go with it: the client read
// the cut answer and the whole one side by side, or one tool call twice. What an earlier round of the turn wrote there
// is part of the answer and stays.
package splice.head.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.FailureCause
import splice.core.index.WireBlockIndex
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.Usage
import splice.core.turn.WatchdogBudget
import splice.core.util.ElapsedClock
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.stream.FoldConfig
import splice.head.MockChatGptUpstream
import splice.head.RecordingSink2
import splice.head.TestResponsesProvider
import splice.head.admission.admittedSlot
import splice.head.compact.CompactStats
import splice.head.perf.PerfStats
import splice.head.pipeline.TurnPipeline
import splice.head.round.RunnerSignals
import splice.head.scripted.ClientRequest
import splice.head.scripted.HeadShape
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.head.testVoice
import splice.head.turn.TurnDrive
import splice.head.turn.TurnInputs
import splice.head.turn.TurnSlot
import splice.head.turn.TurnTelemetry
import splice.head.usage.OutputClamp
import splice.head.wire.BufferingWireSink
import splice.head.wire.ClientChannel
import splice.head.wire.ImmediateSseWriter
import splice.head.wire.TurnTerminal
import splice.upstream.BuiltTurn
import splice.upstream.ClientFrameEmitted
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.RoundBody
import splice.upstream.RoundInterceptor
import splice.upstream.StreamRead
import splice.upstream.StreamTranslator
import splice.upstream.TurnSignals
import splice.upstream.retry.InflightGate
import splice.upstream.retry.LiveLimit
import splice.upstream.retry.TurnWatchdog
import splice.upstream.sse.WireSink
import splice.upstream.transport.BodyChannelSource
import splice.upstream.transport.UpstreamResponse
import java.net.SocketException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

private const val OK = 200
private const val CUT_TEXT = "The answer is"
private const val WHOLE_TEXT = "The answer is forty-two."
private const val EARLIER_TEXT = "Running the numbers."
private const val FOLD_MODEL = "gpt-5.5"

/** Two frames of a Responses answer, up to the text it was cut in. */
private const val OPENING =
    "data: {\"type\":\"response.created\",\"response\":{\"id\":\"r\",\"status\":\"in_progress\",\"output\":[]}}\n\n" +
        "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"message\"}}\n\n"

private const val ENDING =
    "data: {\"type\":\"response.output_item.done\",\"output_index\":0}\n\n" +
        "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"status\":\"completed\",\"output\":[]," +
        "\"usage\":{\"input_tokens\":12,\"output_tokens\":5}}}\n\n"

private class DraftTestAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-draft", "acct-draft")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** The client's stream, which these rounds write no ending to. */
private class DraftTerminal : TurnTerminal, WireSink by RecordingSink2() {
    override val hasEnded: Boolean = false

    override suspend fun ensureStarted() = Unit
    override suspend fun emitTerminal(hasToolUse: Boolean, incomplete: Boolean, usage: Usage) = Unit
    override suspend fun emitError(cause: FailureCause) = Unit
    override fun abandon() = Unit
}

/** The text that reaches the client, delta by delta. */
private class ShownTextSink(blocks: RecordingSink2 = RecordingSink2()) : WireSink by blocks {
    val texts = mutableListOf<String>()

    override suspend fun textDelta(index: WireBlockIndex, text: String) {
        texts += text
    }
}

/** A body whose connection resets once what already arrived was read. */
@OptIn(InternalAPI::class)
private class ResetAfterRead(body: ByteChannel) : ByteReadChannel by body {
    override suspend fun awaitContent(min: Int): Boolean = throw SocketException("Connection reset")
}

/** [base], telling the test once the text a round is cut in is in the sink the turn answers from. */
private class TellsOnceWritten(
    private val base: Provider,
    private val written: CompletableDeferred<Unit>,
) : Provider by base {
    override fun streamTranslator(meta: TurnMeta, signals: TurnSignals): StreamTranslator {
        val translator = base.streamTranslator(meta, signals)
        return StreamTranslator { events, sink ->
            val telling = object : WireSink by sink {
                override suspend fun textDelta(index: WireBlockIndex, text: String) {
                    sink.textDelta(index, text)
                    if (text == CUT_TEXT) written.complete(Unit)
                }
            }
            translator.driveTurn(events, telling)
        }
    }
}

/** [base], asking it twice for each round and answering with both, as code mode does when a script it ran leaves the
 *  client nothing to do. */
private class AsksTwice(private val base: Provider) : Provider by base {
    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(
            roundInterceptor = RoundInterceptor { bodyJson, _, postRound ->
                val _ = postRound(bodyJson)
                postRound(bodyJson)
            },
        )
}

class TornAttemptDraftTest {

    /** gpt-5.5 over SSE: the fold holds a round's text back until the round proves whole, so the client has seen
     *  nothing when the connection resets, and the second attempt answers onto the same buffer. */
    @Test
    fun `text a fold held from a torn attempt is not flushed beside the answer that replaced it`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val mock = MockChatGptUpstream()
        val client = HttpClient(CIO)
        val shown = ShownTextSink()
        val held = BufferingWireSink(shown)
        val drive = drive(tmp)
        val inputs = WsRoundInputs(
            drive = drive,
            body = RoundBody.Text("{}"),
            sink = held,
            scope = this,
            turnJob = Job(),
            frameEmittedThisRound = ClientFrameEmitted { false },
            eventsBase = 0,
        )
        val consume = consume(tmp)
        try {
            val saved = client.post("${mock.baseUrl}/v1/responses") {
                setBody("""{"instructions":"SCENARIO:hello"}""")
            }
            val torn = arrived(OPENING + textFrame(CUT_TEXT))
            val first = consume.consume(inputs, UpstreamResponse(saved, BodyChannelSource { ResetAfterRead(torn) }))
            assertTrue(first is StreamRead.Torn, "precondition: the reset is one the request is sent again for")

            val whole = arrived(OPENING + textFrame(WHOLE_TEXT) + ENDING).also { it.close() }
            val second = consume.consume(inputs, UpstreamResponse(saved, BodyChannelSource { whole }))
            assertTrue(second is StreamRead.Read, "the second attempt reads to its end")
            held.flush()

            assertEquals(WHOLE_TEXT, shown.texts.joinToString(""))
        } finally {
            inputs.turnJob.cancel()
            drive.slot.release()
            client.close()
            mock.stop()
        }
    }

    @Test
    fun `a non-stream answer holds nothing of an attempt torn mid-answer`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val written = CompletableDeferred<Unit>()
            provider.script(
                reply { responsesStart(); responsesText(CUT_TEXT); awaitSignal(written); cut() },
                reply { responsesAnswer(WHOLE_TEXT) },
            )
            val head = custom("torn-collect") { tuning, log ->
                TellsOnceWritten(TestResponsesProvider(tuning, reasoning, log = log), written)
            }

            val answer = head.client.send(ClientRequest(stream = false))

            assertEquals(OK, answer.status, answer.describe())
            assertEquals(2, provider.requests.size, "the torn request is sent once more")
            assertEquals(listOf(WHOLE_TEXT), texts(answer.body), answer.describe())
        }
    }

    /** A fold holds the text of every round code mode asks for within one of its own, and a non-stream answer holds
     *  it again: a tear in the second round takes that round's text from both, and the first round's from neither. */
    @Test
    fun `a torn round keeps the text of the round before it`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val written = CompletableDeferred<Unit>()
            provider.script(
                reply { responsesAnswer(EARLIER_TEXT) },
                reply { responsesStart(); responsesText(CUT_TEXT); awaitSignal(written); cut() },
                reply { responsesAnswer(WHOLE_TEXT) },
            )
            val fold = FoldConfig(models = setOf(FOLD_MODEL), markerText = "Continue.")
            val head = custom("torn-second-round", HeadShape(model = FOLD_MODEL)) { tuning, log ->
                TellsOnceWritten(AsksTwice(TestResponsesProvider(tuning, reasoning, fold = fold, log = log)), written)
            }

            val answer = head.client.send(ClientRequest(stream = false))

            assertEquals(OK, answer.status, answer.describe())
            assertEquals(listOf(EARLIER_TEXT, WHOLE_TEXT), texts(answer.body), answer.describe())
        }
    }

    /** The text blocks of a non-stream answer, in order. */
    private fun texts(body: String): List<String?> =
        Json.parseToJsonElement(body).jsonObject.getValue("content").jsonArray
            .map { it.jsonObject["text"]?.jsonPrimitive?.content }

    private val reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed")

    private fun textFrame(text: String): String =
        "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"$text\"}\n\n"

    /** A body holding [text], still open. */
    private suspend fun arrived(text: String): ByteChannel =
        ByteChannel(autoFlush = true).also { it.writeStringUtf8(text) }

    private fun provider(): Provider = TestResponsesProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "codex", label = "claudex"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                models = listOf(ModelEntry(FOLD_MODEL, "GPT-5.5", contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            ),
            pinnedModel = "gpt-5.5",
            auth = DraftTestAuth(),
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:1"),
            watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
            loginCommand = "claudex login",
        ),
        reasoning = reasoning,
    )

    private fun consume(tmp: Path): SseRoundConsume {
        val provider = provider()
        return SseRoundConsume(
            provider,
            ZeroEventFailure(provider, log = {}),
            TurnTelemetry("codex", PerfStats(tmp.resolve("perf.jsonl")), log = {}, clock = ElapsedClock { 0L }),
            TearAwareEvents(provider, log = {}),
        )
    }

    private suspend fun drive(tmp: Path): TurnDrive = TurnDrive(
        inputs = TurnInputs(
            built = BuiltTurn(
                requestBody = buildJsonObject { },
                meta = TurnMeta(
                    compact = false,
                    reasoning = TurnReasoning(
                        showReasoning = ReasoningDisplay.TEXT,
                        effort = "high",
                        summary = "detailed",
                        budgetTokens = null,
                    ),
                    route = TurnRoute(
                        stream = true,
                        originalModel = "claude-codex--gpt-5.5",
                        upstreamModel = "gpt-5.5",
                        clientMaxTokens = 100,
                    ),
                ),
                extraHeaders = emptyMap(),
                toolSearch = null,
            ),
            slot = TurnSlot(InflightGate(LiveLimit { 1 }).admittedSlot()) {},
            t0 = 0,
            perf = TurnPerf(),
            trace = null,
            voice = testVoice,
        ),
        emitter = DraftTerminal(),
        watchdog = TurnWatchdog(WatchdogBudget(10.seconds, 10.seconds, 30.seconds)),
        pipeline = TurnPipeline(
            CompactStats(tmp.resolve("compact.jsonl")),
            log = {},
            clampOutput = OutputClamp { it },
        ),
        signals = RunnerSignals(),
        channel = ClientChannel(
            ImmediateSseWriter(writeRaw = { _ -> }, flushRaw = {}),
            Mutex(),
            AtomicBoolean(false),
        ),
    )
}
