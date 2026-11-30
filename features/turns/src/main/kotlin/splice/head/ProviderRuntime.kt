// NEW: gateway-no-heads. A provider served by the gateway directly, with no head: the same turn-serving assembly a head
// holds (TurnService), with nothing of a head's own in front of it, no bound port and no legacy door. The gateway
// admitted the caller at its own door before it calls here, so a gateway turn carries its body, door and window
// ([GatewayTurn]) and never its own credential upstream (GatewayUpstreamHeaders): the provider runs it on the
// credential it holds, or answers that it holds none.
package splice.head

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.failure.VoiceFacts
import splice.core.head.CompactionHold
import splice.core.head.GateHealth
import splice.core.head.RateLimitHealth
import splice.core.head.TurnRouteLifetime
import splice.core.topology.ForwardHeaders
import splice.core.usage.QuotaFull
import splice.upstream.Provider
import java.util.concurrent.atomic.AtomicInteger

public class ProviderRuntime(
    provider: Provider,
    assembled: HeadDeps,
    voiceFacts: VoiceFacts = VoiceFacts(),
    forwarded: ForwardHeaders = ForwardHeaders(emptyList()),
) : TurnRouteLifetime {
    /** [assembled], with no other head to hand a turn to: a gateway turn is this provider's and nothing relays it to a
     *  head server (door-default's hand-off to another head is a head's, so it is closed here whatever the caller
     *  assembled). */
    private val deps: HeadDeps = assembled.copy(traffic = assembled.traffic.copy(others = OtherHeads { null }))

    private val turns = TurnService(
        provider,
        deps,
        voiceFacts,
        GatewayUpstreamHeaders(CallerHeaders(deps, forwarded), deps.policy.forwardClientAuth),
    )

    /** Calls still inside [serve] or [countTokens]: the drain waits for them as a head's engine does for its own. */
    private val calls = AtomicInteger()
    private val activeCalls = ActiveCalls(calls::get)
    private val lifecycle = Mutex()
    private var phase = Phase.SERVING
    private var drained = false

    override val key: String get() = turns.provider.key

    override val handsOver: Boolean get() = turns.provider.finishesTurnsWhenRetired

    override val compactionHold: CompactionHold = CompactionHold(turns.window::holdCompactions)

    /** The gateway's turns on this provider, read as a head's gate is: what a restart waits for and would cut. */
    override fun gate(): GateHealth = turns.diagnostics.healthSnapshot(running = phase == Phase.SERVING, port = 0).gate

    /** The gateway's own [turn], with no door of this provider's own: [call] is served straight into admission, the
     *  body, door and window being [turn]'s and every header the call's. */
    public suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        counted {
            GatewayTurns.attach(call, turn)
            turns.admission.handleMessages(call, turns.admission.arrivalTime())
        }
    }

    /** A count of [turn]'s body, scaled to the window [turn] names. */
    public suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
        counted {
            GatewayTurns.attach(call, turn)
            turns.countTokens.handleCountTokens(call)
        }
    }

    public fun modelsJson(): String = turns.diagnostics.modelsJson()

    /** The plan window the provider reads fully used now, if one is: a reading, never a refusal (V4-452). */
    public fun quotaFull(): QuotaFull? = deps.turnQuota.full(deps.traffic.held)

    /** Its errors since it started, at the provider and inside splice, the turns that met the provider's rate limit,
     *  and its inflight gate: what a head's /api/heads entry carries, kept by this runtime for the gateway's turns. */
    public fun health(): ProviderHealth {
        val counts = turns.diagnostics.healthSnapshot(running = phase == Phase.SERVING, port = 0)
        return ProviderHealth(
            counts.localOriginErrors,
            counts.providerErrors,
            turns.diagnostics.rateLimitSnapshot(),
            counts.gate,
        )
    }

    /** The refusal this route holds: milliseconds until its provider stops refusing turns, 0 when none ([HeadDeps]). */
    public fun providerResetForMs(): Long = deps.providerResetForMs(turns.provider)

    /** No listener to bind: starting is the driver's fresh health baseline and the admission window opening. */
    public fun start() {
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

    private suspend inline fun counted(block: () -> Unit) {
        calls.incrementAndGet()
        try {
            block()
        } finally {
            calls.decrementAndGet()
        }
    }
}

/** A provider's error counters since its runtime started, and its inflight gate now ([ProviderRuntime.health]). */
public data class ProviderHealth(
    public val localOriginErrors: Long,
    public val providerErrors: Long,
    public val rateLimit: RateLimitHealth,
    /** Its inflight gate as a head's health reads one: why each admitted turn is where it is, and who waits. */
    public val gate: GateHealth,
)
