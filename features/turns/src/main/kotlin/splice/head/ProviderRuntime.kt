// NEW: gateway-no-heads. A provider served by the gateway directly, with no head: the same turn-serving assembly a head
// holds (TurnService), with nothing of a head's own in front of it, no bound port and no legacy door. The gateway
// admitted the caller at its own door before it calls here, so a gateway turn carries its body, door and window
// ([GatewayTurn]) and never its own credential upstream (GatewayUpstreamHeaders): the provider runs it on the
// credential it holds, or answers that it holds none.
//
// control-acts-by-provider (Nov 30, 2026): it is also what the control plane acts on when an act names the provider
// (Head), since it is what carries the provider's turns: its health and gate, its held turns and its answers. It is
// never restarted in place, since it carries every session's turns. Everything a head has as a THING (a port, a
// launcher) it reports as absent.
package splice.head

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.failure.HeadVoice
import splice.core.failure.VoiceFacts
import splice.core.head.CompactionHold
import splice.core.head.GateHealth
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.head.HeldSayings
import splice.core.head.HeldTurnReading
import splice.core.head.ProviderAnswer
import splice.core.head.RateLimitHealth
import splice.core.head.RefusingReading
import splice.core.head.TurnRouteLifetime
import splice.core.topology.ForwardHeaders
import splice.core.usage.QuotaFull
import splice.head.relay.ResponsesRelayTurns
import splice.head.usage.CompareSends
import splice.head.usage.HeadCompareSends
import splice.head.usage.HeadProviderReplies
import splice.head.usage.ProviderReplyObserver
import splice.http.ingress.IngressCalls
import splice.upstream.Provider

// why: a provider the gateway serves binds no listener of its own; its turns arrive on the gateway's door.
private const val NO_PORT = 0

public class ProviderRuntime(
    provider: Provider,
    assembled: HeadDeps,
    voiceFacts: VoiceFacts = VoiceFacts(),
    forwarded: ForwardHeaders = ForwardHeaders(emptyList()),
) : TurnRouteLifetime {
    private val turns = TurnRuntimeInputs(provider, assembled, voiceFacts, forwarded).forGateway()

    /** The compaction replays this provider holds, and the voice its lines are said in, as a head's listener exposed
     *  them to its own module. */
    internal val compactionReplay get() = turns.compactionReplay
    internal val voice: HeadVoice get() = turns.voice

    /** Only this provider's replies, not unrelated traffic on the gateway's shared listener. */
    private val calls = IngressCalls()
    private val activeCalls = ActiveCalls { calls.count }
    private val lifecycle = Mutex()

    /** Read off the lock by [head]'s health, so a status read never waits behind a stop's drain. */
    @Volatile
    private var phase = Phase.SERVING
    private var drained = false

    override val key: String get() = turns.provider.key

    override val handsOver: Boolean get() = turns.provider.finishesTurnsWhenRetired

    override val compactionHold: CompactionHold = CompactionHold(turns.window::holdCompactions)

    /** The gateway's turns on this provider, read as a head's gate is: what a restart waits for and would cut. */
    override fun gate(): GateHealth = turns.diagnostics.healthSnapshot(running = phase == Phase.SERVING, port = 0).gate

    /** This runtime as the control plane acts on it when an act names the provider: the record a head has, with no
     *  port and no launcher of its own. */
    public val head: Head = AsHead()

    /** Independent sends (the Playground's) report through this provider's retained answer and credential hold. */
    public val providerReplies: ProviderReplyObserver = HeadProviderReplies(turns.deps, provider.auth)

    /** A Compare models send borrows this provider's budget and stores, so it is weighed and recorded like a turn. */
    public val compareSends: CompareSends = HeadCompareSends(turns.deps)

    /** The gateway's own [turn], with no door of this provider's own: [call] is served straight into admission, the
     *  body, door and window being [turn]'s and every header the call's. */
    public suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        calls.track(call) {
            GatewayTurns.attach(call, turn)
            turns.admission.handleMessages(call, turns.admission.arrivalTime())
        }
    }

    private val relayed: ResponsesRelayTurns? = turns.provider.responsesRelay?.let { relay ->
        ResponsesRelayTurns(turns.provider, relay, turns.deps, turns.window, turns.voice)
    }

    /** Whether this provider's upstream takes a Responses request as a client sent it ([relayResponses]). */
    public val relaysResponses: Boolean get() = relayed != null

    /** The gateway's Responses request [turn], sent to this provider's upstream as it came and answered into [call]
     *  with the upstream's own stream. Only for a provider that [relaysResponses]. */
    public suspend fun relayResponses(call: ApplicationCall, turn: GatewayTurn) {
        val relay = checkNotNull(relayed) { "provider ${turns.provider.key} takes no Responses request as it came" }
        calls.track(call) { relay.serve(call, turn) }
    }

    /** A count of [turn]'s body, scaled to the window [turn] names. */
    public suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
        calls.track(call) {
            GatewayTurns.attach(call, turn)
            turns.countTokens.handleCountTokens(call)
        }
    }

    /** The plan window the provider reads fully used now, if one is: a reading, never a refusal (V4-452). */
    public fun quotaFull(): QuotaFull? = turns.deps.turnQuota.full(turns.deps.traffic.held)

    /** Its errors since it started, at the provider and inside splice, the turns that met the provider's rate limit,
     *  and its inflight gate: what a head's /api/heads entry carries, kept by this runtime for the gateway's turns. */
    public fun health(): ProviderHealth {
        val counts = turns.diagnostics.healthSnapshot(running = phase == Phase.SERVING, port = 0)
        return ProviderHealth(
            counts.localOriginErrors,
            counts.providerErrors,
            turns.diagnostics.rateLimitSnapshot(),
            counts.gate,
            turns.deps.seams.reports.leftOut.reading(),
        )
    }

    /** The refusal this route holds: milliseconds until its provider stops refusing turns, 0 when none ([HeadDeps]). */
    public fun providerResetForMs(): Long = turns.deps.providerResetForMs(turns.provider)

    /** No listener to bind: opening is the driver's fresh health baseline and the admission window opening. The
     *  assembly opens a runtime once, as it builds it, and the daemon closes it; nothing opens it again. */
    public fun open() {
        turns.driver.resetHealth()
        turns.driver.headStarted()
        turns.open()
    }

    override suspend fun drain(): Unit = lifecycle.withLock { drainLocked() }

    override suspend fun stop(): Unit = lifecycle.withLock { closeLocked() }

    /** Close admission at handover and keep only responses already started, with no further writes to the books. */
    override suspend fun retire(): Int = lifecycle.withLock {
        if (phase != Phase.SERVING) return@withLock 0
        if (!turns.provider.finishesTurnsWhenRetired) {
            closeLocked()
            return@withLock 0
        }
        turns.window.close()
        val kept = turns.retire()
        phase = Phase.RETIRED
        kept
    }

    /** Wait for the retained replies before closing the runtime. A regular stop may cut them while this waits. */
    override suspend fun finish(withinMs: Long) {
        turns.awaitTurns(activeCalls, withinMs)
        stop()
    }

    private suspend fun drainLocked() {
        if (phase == Phase.CLOSED || drained) return
        turns.window.close()
        turns.settle(activeCalls)
        drained = true
    }

    private suspend fun closeLocked() {
        if (phase == Phase.CLOSED) return
        drainLocked()
        turns.close(retired = phase == Phase.RETIRED)
        phase = Phase.CLOSED
    }

    private enum class Phase { SERVING, RETIRED, CLOSED }

    /** The runtime's readings and lifetime under a head's name; its lifetime is the runtime's own. */
    private inner class AsHead : Head {
        override val key: String get() = this@ProviderRuntime.key

        override val label: String get() = turns.provider.label

        override val port: Int get() = NO_PORT

        override val handsOver: Boolean get() = turns.provider.finishesTurnsWhenRetired

        override val heldSayings: HeldSayings = HeldSayings { turns.deps.traffic.liveTurns.sayings() }

        /** The assembly opens the runtime and the daemon closes it, and the control plane neither starts nor restarts it
         *  (HeadRoutes keeps those acts a head's, and a login's change asks the login, ProviderLoginRestart): a restart
         *  in place would end every session's turns to this provider, and reopening after the daemon's stop would
         *  admit turns over books already flushed. Both are therefore no acts at all. */
        override suspend fun start() = Unit

        override suspend fun restart() = Unit

        override fun healthSnapshot(): HeadHealth = turns.diagnostics.healthSnapshot(phase == Phase.SERVING, NO_PORT)

        override fun rateLimitSnapshot(): RateLimitHealth = turns.diagnostics.rateLimitSnapshot()

        override fun providerAnswer(): ProviderAnswer? = turns.deps.stores.usageStore.providerAnswer()

        override fun providerAnswer(account: String?): ProviderAnswer? = turns.providerAnswer(account)

        override fun quotaFull(): QuotaFull? = this@ProviderRuntime.quotaFull()

        override fun providerResetForMs(): Long = this@ProviderRuntime.providerResetForMs()

        override fun heldTurns(): List<HeldTurnReading> = turns.heldTurns()

        override fun refusing(): RefusingReading? = turns.admission.refusing()

        override suspend fun drain() = this@ProviderRuntime.drain()

        override suspend fun stop() = this@ProviderRuntime.stop()

        override suspend fun retire(): Int = this@ProviderRuntime.retire()

        override suspend fun finish(withinMs: Long) = this@ProviderRuntime.finish(withinMs)
    }
}

/** A provider's error counters since its runtime started, and its inflight gate now ([ProviderRuntime.health]). */
public data class ProviderHealth(
    public val localOriginErrors: Long,
    public val providerErrors: Long,
    public val rateLimit: RateLimitHealth,
    /** Its inflight gate as a head's health reads one: why each admitted turn is where it is, and who waits. */
    public val gate: GateHealth,
    /** Each request field its turns ran without because splice does not know it, to how many turns that was: the
     *  gateway's turns and those of every head on the provider. */
    public val leftOutFields: Map<String, Long>,
)
