// One turn on Sol behind the claudex head, as the tests that hand a turn to one part of the head build it: the login,
// the provider, the turn's facts, its drive and the day its trace is kept under. A test names only what it changes.
package splice.head

import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.buildJsonObject
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.TurnVoice
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesReplies
import splice.head.admission.admittedSlot
import splice.head.compact.CompactStats
import splice.head.pipeline.TurnPipeline
import splice.head.round.RunnerSignals
import splice.head.turn.TurnDrive
import splice.head.turn.TurnInputs
import splice.head.turn.TurnSlot
import splice.head.usage.OutputClamp
import splice.head.wire.ClientChannel
import splice.head.wire.ClientInbound
import splice.head.wire.ImmediateSseWriter
import splice.head.wire.TraceStore
import splice.head.wire.TurnTerminal
import splice.head.wire.TurnTrace
import splice.storage.ActivityDays
import splice.upstream.BuiltTurn
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.failure.Replies
import splice.upstream.retry.InflightGate
import splice.upstream.retry.LiveLimit
import splice.upstream.retry.TurnWatchdog
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/** Where a provider no test sends through points: a port nothing listens on. */
private const val UNSENT_URL = "http://127.0.0.1:1"

private const val TRACE_DAY_EPOCH_MS = 1_789_725_600_000L

/** The file [codexDayStore] keeps its one day in. */
internal const val CODEX_DAY_FILE = "codex-2026-09-18.jsonl"

/** A login whose bearer never changes, not even by a refresh. */
internal class FixedLogin(private val token: String = "tok") : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer(token, "acct")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** The claudex head's provider, sending to [baseUrl] and reading its failures as [replies] does. */
internal fun claudexProvider(
    baseUrl: String = UNSENT_URL,
    replies: Replies = Replies(ResponsesReplies),
): TestResponsesProvider = TestResponsesProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "codex", label = "claudex"),
        catalog = solCatalog(),
        pinnedModel = "gpt-5.6-sol",
        auth = FixedLogin(),
        locations = ProviderLocations(baseUrl = baseUrl),
        watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
        loginCommand = "claudex login",
    ),
    reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
    replies = replies,
)

/** An API-key head's provider: Sol under the `claude-openai--` prefix, with no login command to name. */
internal fun openAiProvider(
    baseUrl: String = UNSENT_URL,
    auth: RefreshableAuthProvider = FixedLogin(),
): TestResponsesProvider = TestResponsesProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "openai", label = "openai"),
        catalog = solCatalog().copy(discoveryPrefix = "claude-openai--"),
        pinnedModel = "gpt-5.6-sol",
        auth = auth,
        locations = ProviderLocations(baseUrl = baseUrl),
        watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
    ),
    reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
)

/** A fresh turn's facts: Sol at high effort with its reasoning shown. */
internal fun solMeta(stream: Boolean = true): TurnMeta = TurnMeta(
    compact = false,
    reasoning = TurnReasoning(ReasoningDisplay.TEXT, effort = "high", summary = "detailed", budgetTokens = null),
    route = TurnRoute(
        stream = stream,
        originalModel = "claude-codex--gpt-5.6-sol",
        upstreamModel = "gpt-5.6-sol",
        clientMaxTokens = 100,
    ),
)

/** A fresh drive on the one slot of a gate of its own, which the caller releases. Compactions are counted in
 *  [compactFile]. */
internal suspend fun solDrive(
    emitter: TurnTerminal,
    compactFile: Path,
    log: LogSink = LogSink { },
    meta: TurnMeta = solMeta(),
    perf: TurnPerf = TurnPerf(),
    trace: TurnTrace? = null,
    voice: TurnVoice = testVoice,
    watchdog: TurnWatchdog = TurnWatchdog(WatchdogBudget(10.seconds, 10.seconds, 30.seconds)),
    clientGone: Boolean = false,
): TurnDrive = TurnDrive(
    inputs = TurnInputs(
        built = BuiltTurn(buildJsonObject { }, meta, extraHeaders = emptyMap(), toolSearch = null),
        slot = TurnSlot(InflightGate(LiveLimit { 1 }).admittedSlot()) {},
        t0 = 0,
        perf = perf,
        trace = trace,
        voice = voice,
    ),
    emitter = emitter,
    watchdog = watchdog,
    pipeline = TurnPipeline(CompactStats(compactFile), log, OutputClamp { it }),
    signals = RunnerSignals(),
    channel = ClientChannel(
        ImmediateSseWriter(writeRaw = { _ -> }, flushRaw = {}),
        Mutex(),
        AtomicBoolean(clientGone),
    ),
)

/** The codex head's trace store in [dir], whose clock stands on the day of [CODEX_DAY_FILE]. */
internal fun codexDayStore(dir: Path): TraceStore = syntheticTraceStore(
    ActivityDays(dir, "codex", retentionDays = 7, clock = WallClock { TRACE_DAY_EPOCH_MS }, ownerOnly = true),
    head = "codex",
    maxBodyChars = 4096,
    now = WallClock { TRACE_DAY_EPOCH_MS },
)

/** The trace of one turn of [meta] in [dir], begun on that day. */
internal fun codexDayTrace(dir: Path, meta: TurnMeta): TurnTrace =
    codexDayStore(dir).begin(meta, ClientInbound("POST", "/v1/messages", emptyMap(), "synthetic request"))
