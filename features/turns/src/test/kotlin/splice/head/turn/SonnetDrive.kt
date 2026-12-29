// One drive of a non-stream Sonnet turn with no upstream and no HeadServer, for the tests of what a finished turn's
// counters become: the usage stamp's and the economics seam's.
package splice.head.turn

import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.buildJsonObject
import splice.core.perf.TurnPerf
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.head.admission.admittedSlot
import splice.head.compact.CompactStats
import splice.head.pipeline.TurnPipeline
import splice.head.round.RunnerSignals
import splice.head.testVoice
import splice.head.usage.OutputClamp
import splice.head.wire.ClientChannel
import splice.head.wire.CollectingTerminal
import splice.head.wire.ImmediateSseWriter
import splice.head.wire.UsagePayloadBuilder
import splice.upstream.BuiltTurn
import splice.upstream.RoundInterceptor
import splice.upstream.retry.InflightGate
import splice.upstream.retry.LiveLimit
import splice.upstream.retry.TurnWatchdog
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/** A fresh drive on every call, with its own admitted slot, perf and channel. The caller releases the slot. */
internal suspend fun sonnetDrive(
    compactLog: Path,
    log: LogSink,
    interceptor: RoundInterceptor? = null,
): TurnDrive = TurnDrive(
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
                    stream = false,
                    originalModel = "claude-anthropic--sonnet-4-6",
                    upstreamModel = "sonnet-4-6",
                    clientMaxTokens = 100,
                ),
            ),
            extraHeaders = emptyMap(),
            toolSearch = null,
            roundInterceptor = interceptor,
        ),
        slot = TurnSlot(InflightGate(LiveLimit { 1 }).admittedSlot()) {},
        t0 = 0,
        perf = TurnPerf(),
        trace = null,
        voice = testVoice,
    ),
    emitter = CollectingTerminal("sonnet-4-6", UsagePayloadBuilder { buildJsonObject { } }, voice = testVoice),
    watchdog = TurnWatchdog(WatchdogBudget(10.seconds, 10.seconds, 30.seconds)),
    pipeline = TurnPipeline(CompactStats(compactLog), log = log, clampOutput = OutputClamp { it }),
    signals = RunnerSignals(),
    channel = ClientChannel(
        ImmediateSseWriter(writeRaw = { _ -> }, flushRaw = {}),
        Mutex(),
        AtomicBoolean(false),
    ),
)
