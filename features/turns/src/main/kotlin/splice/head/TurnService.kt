// NEW: gateway-no-heads. The turn-serving assembly both ingress paths instantiate: a head's own listener (HeadServer)
// and the gateway's provider runtime (ProviderRuntime) hold one of these and differ only in what stands in front of
// it. What is here is everything a provider's turn needs and nothing a listener does: admission, the driver, the body
// read and parse, count_tokens, compaction replay, the head's voice and the shared drain. A head owns its port and its
// legacy door (ClientAuth); a provider the gateway serves owns neither, so nothing of either is in this class.
package splice.head

import splice.core.failure.HeadVoice
import splice.core.failure.VoiceFacts
import splice.core.head.HeldTurnReading
import splice.core.head.ProviderAnswer
import splice.core.topology.ForwardHeaders
import splice.core.util.WallClockTime
import splice.head.admission.AdmissionGate
import splice.head.admission.AdmissionResponses
import splice.head.admission.AdmissionTelemetry
import splice.head.admission.AdmissionWindow
import splice.head.admission.GateRefusals
import splice.head.admission.HeadAdmission
import splice.head.compact.CompactionPreflight
import splice.head.compact.CompactionReplay
import splice.head.turn.TurnDriver
import splice.head.turn.TurnPreparation
import splice.head.turn.TurnState
import splice.storage.io.AsyncFileIo
import splice.upstream.Provider
import java.util.concurrent.TimeUnit

/** What both routes run on. Listening, admission at a legacy door and handing off to another
 *  head belong to the listener, not to the provider's dependencies. */
internal class TurnRuntimeInputs(
    val provider: Provider,
    val deps: HeadDeps,
    val voiceFacts: VoiceFacts,
    forwarded: ForwardHeaders,
) {
    private val callers = CallerHeaders(deps, forwarded)

    fun forListener(others: OtherHeads?): TurnService = TurnService(provider, deps, voiceFacts, callers, others)

    fun forGateway(): TurnService {
        val headers = GatewayUpstreamHeaders(callers, deps.policy.forwardClientAuth)
        return TurnService(provider, deps, voiceFacts, headers)
    }
}

internal class TurnService(
    val provider: Provider,
    val deps: HeadDeps,
    voiceFacts: VoiceFacts,
    upstream: UpstreamHeaders,
    others: OtherHeads? = null,
) {
    val compactionReplay = CompactionReplay(
        deps.stores.compaction.compactionRecordings,
        clock = deps.seams.clock,
        heap = deps.seams.requestMaterializationGate.heap,
    )

    /** Slice 2: every line this provider writes a person comes from here (one voice). Read on the provider's wall clock,
     *  which its holds wait on, so a hold line names the time its wait ends at. */
    val voice: HeadVoice = HeadVoice(
        provider.label,
        provider.loginCommand.ifEmpty { null },
        voiceFacts,
        WallClockTime(deps.traffic.upstream.retryWall),
    )
    val driver = TurnDriver(provider, deps, compactionReplay, voice)

    init {
        // Failure-handling slice 5: a login joining the provider and a quota reading turned allowed each wake its held turns.
        val holds = deps.traffic.liveTurns.holds
        // The journal says when it happened: on Nov 12, 2026 a login was added while eleven turns waited, and no line
        // told whether any of them had heard it.
        val joins = deps.quotaBundle.accountPool?.joins
        joins?.whenJoined {
            val waiting = holds.joined()
            if (waiting > 0) deps.log("[${provider.key}] a login joined: $waiting waiting turn(s) asked to move\n")
        }
        // A login reset at its provider comes back at once, and the journal says which one and why.
        joins?.whenEarlyReset { label, ended ->
            val windows = ended.joinToString(" and ")
            deps.log("[${provider.key}] login $label reads $windows reset before its time: its hold ended\n")
        }
        deps.quotaBundle.onAllowed { holds.allowed() }
    }

    val window = AdmissionWindow()
    val responses = AdmissionResponses(voice)
    private val bodyReader = RequestBodyReader(deps.policy.requestReadTimeoutMs)
    private val bodyParse = AnthropicBodyParse()
    private val admissionGate = AdmissionGate(
        provider,
        deps,
        window,
        responses,
        CompactionPreflight(provider.catalog, deps.stores.perfStats),
        GateRefusals(driver::recordGateRefusal),
    )
    val diagnostics = HeadDiagnostics(
        provider,
        deps.traffic.gate,
        driver,
        deps.stores.captures.wireTap,
        deps.traffic.watchdog,
    )
    val admission = HeadAdmission(
        deps,
        admissionGate,
        AdmissionTelemetry(deps.traffic.gate, deps.seams.clock),
        TurnPreparation(provider, deps, bodyReader, bodyParse, upstream, compactionReplay, others),
        responses,
        driver,
    )
    val countTokens = CountTokens(provider, deps, admissionGate, bodyReader, bodyParse, responses, others)

    fun open() {
        provider.onRouteStart()
        window.open()
    }

    /** The turns this provider holds until their cause lifts (failure-handling slice 5), oldest first. */
    fun heldTurns(): List<HeldTurnReading> = deps.traffic.liveTurns.list()
        .mapNotNull { it.state as? TurnState.Held }
        .sortedBy { it.since }
        .map { HeldTurnReading(it.until?.epochSecond, it.login, it.cause, it.heapBytes) }

    /** The newest answer of [account]'s own credential, never another account's route-wide answer; [account] null is
     *  the provider's own credential, which a route with no pool also reads unscoped. */
    fun providerAnswer(account: String?): ProviderAnswer? {
        val auth = if (account == null) {
            provider.auth
        } else {
            deps.quotaBundle.activePool?.members?.singleOrNull { it.label == account }?.auth
        }
        val scoped = auth?.let(deps.stores.usageStore::providerAnswer)
        return scoped ?: deps.stores.usageStore.unscopedProviderAnswer().takeIf {
            account == null && deps.quotaBundle.activePool == null
        }
    }

    /** The half of a drain that does not depend on how a request arrives. The caller has already refused new turns;
     *  this waits for running ones up to the stop-drain budget, then cuts whatever is still driving with the restart
     *  line, and waits for the gate and the replies still being written ([activeCalls]) within the seal budget.
     *  The listener closes admission first so it can also stop accepting connections. */
    suspend fun settle(activeCalls: ActiveCalls) {
        val gate = deps.traffic.gate
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deps.policy.stopDrainMs)
        var inflight = gate.snapshot().inflight
        while (inflight > 0 && System.nanoTime() < deadlineNs) {
            deps.seams.waiter.wait(STOP_DRAIN_POLL_MS)
            inflight = gate.snapshot().inflight
        }
        if (inflight > 0) {
            deps.log("[${provider.key}] stop: cutting inflight=$inflight with the restart line; forcing engine stop\n")
        }
        // A detached compaction OUTLIVES ITS CLIENT (TurnStreamer): its handed-off slot travels with the drive. One
        // that finished inside the budget released its slot and kept its recording for the retry. End only what is
        // STILL driving once the budget is spent.
        driver.stopActive()
        driver.stopDetached()
        StopSeal(gate, activeCalls, deps.seams.waiter).settle(System.nanoTime() + STOP_SEAL_NS)
    }

    /** After admission closes, keep only turns already answering and hand the shared books to the next daemon. */
    suspend fun retire(): Int {
        provider.onHeadRetire()
        val kept = driver.retireActive()
        deps.stores.perfStats.retired.retire()
        val _ = AsyncFileIo.drain()
        deps.stores.usageStore.freeze()
        deps.stores.economicsStore?.flushNow()
        deps.stores.perfStats.totals?.flushNow()
        deps.log("[${provider.key}] retire: keeping $kept answered turn(s); the next daemon takes the rest\n")
        return kept
    }

    /** Waits, at most [withinMs], for the turns a retired head kept, then for the calls they left at work. */
    suspend fun awaitTurns(activeCalls: ActiveCalls, withinMs: Long) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMs)
        StopSeal(deps.traffic.gate, activeCalls, deps.seams.waiter).settle(end)
        driver.finishCalls(TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()).coerceAtLeast(0))
    }

    /** What closing a provider settles once nothing can reach it: its own stop hook, the rows held for a turn that has
     *  not ended, and its books. [retired] (#523): the books are the next daemon's since the hand-over, and writing them
     *  here would put this process's older copy over what the next daemon has counted since. */
    fun close(retired: Boolean) {
        provider.onHeadStop()
        driver.flushHeldRows()
        if (!retired) {
            deps.stores.usageStore.flushNow()
            deps.stores.economicsStore?.flushNow()
            deps.stores.perfStats.totals?.flushNow()
        }
    }
}

// why: how often a stop looks again for calls still inside a handler: short against the drain budget it waits within,
// long enough that waiting costs nothing.
private const val STOP_DRAIN_POLL_MS = 50L

// The cut turn's seal AND its reply must land before the listener is torn down: a collect turn writes its 529 only
// after the seal (CollectTurn.respond), and the slot releases after that. 250ms came from a 34ms cut on an idle machine
// and lost the reply under a 21-minute parallel gate run (2026-10-09, HeadServerStopDrainTest [false]). 2s is sized for
// a loaded host and still fits the ladder: drain + 2s seal + 2.5s engine stop < HEAD_STOP_BUDGET_MS (50s). Empty
// heads skip this wait entirely, and a released slot ends it early.
private const val STOP_SEAL_NS = 2_000_000_000L
