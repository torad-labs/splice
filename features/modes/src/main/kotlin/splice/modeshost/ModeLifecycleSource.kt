// NEW: modes' per-request turn observation adapter (modes/README.md, "Turn observation"). Maps splice's core
// lifecycle facts onto modes on for the request's head and caller, and fans every attempt, settle and tool-surface
// event back to the listeners those modes began.
package splice.modeshost

import splice.core.client.LocalLaunchHeaders
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.turn.TurnLifecycleDecision
import splice.core.turn.TurnLifecycleKind
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.core.turn.TurnTransport
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeLaunchInfo
import splice.modes.api.ModeNativePrincipal
import splice.modes.api.ModeTransport
import splice.modes.api.ModeTurnDecision
import splice.modes.api.ModeTurnIdentity
import splice.modes.api.ModeTurnKind
import splice.modes.api.ModeTurnListener
import splice.modes.api.ModeTurnObserver
import splice.modes.api.ModeTurnOutcome
import splice.modes.api.ModeTurnRequest
import splice.modes.api.ModeTurnSettle
import splice.modes.api.ModeUpstreamAttempt
import splice.modes.api.ModeUsage

/** Looks up the launch splice knows for one owner, with its liveness and mod opt-out as they stand now. */
public fun interface ModeLaunchLookup {
    public fun find(owner: String): ModeLaunchInfo?
}

public class ModeLifecycleSource(
    private val modesNow: ModesNow,
    private val launch: ModeLaunchLookup,
    private val log: LogSink = LogSink {},
) : TurnLifecycleSource {
    override fun begin(start: TurnLifecycleStart): TurnLifecycleObserver? =
        (admit(start) as? TurnLifecycleDecision.Admitted)?.observer

    override fun observedHeaderPrefixes(): Set<String> {
        val modes = modesNow.held() ?: return emptySet()
        return modes.catalog.modes.flatMapTo(LinkedHashSet()) { mode ->
            val observer = mode.handler as? ModeTurnObserver ?: return@flatMapTo emptySet()
            answered(mode) { observer.observedHeaderPrefixes }.orEmpty()
        }
    }

    override fun admit(start: TurnLifecycleStart): TurnLifecycleDecision {
        val modes = modesNow.held() ?: return TurnLifecycleDecision.NotApplicable
        val caller = ModeSessions.caller(start.identity.caller)
        val observed = observers(modes, start.identity.head, caller)
        if (observed.isEmpty()) return TurnLifecycleDecision.NotApplicable
        val listeners = mutableListOf<ModeListener>()
        for ((mode, observer) in observed) {
            when (val decision = evaluate(modes, mode, observer, start, caller)) {
                is ModeTurnDecision.Denied -> {
                    abortAdmitted(listeners)
                    return TurnLifecycleDecision.Denied(decision.status, decision.reason, decision.code)
                }
                is ModeTurnDecision.Admitted -> listeners += ModeListener(mode.name, decision.listener)
                ModeTurnDecision.NotApplicable -> Unit
            }
        }
        return if (listeners.isEmpty()) {
            TurnLifecycleDecision.NotApplicable
        } else {
            TurnLifecycleDecision.Admitted(Fanout(listeners, log))
        }
    }

    private fun abortAdmitted(listeners: List<ModeListener>) {
        val settle = ModeTurnSettle(ModeTurnOutcome.ERROR, null)
        listeners.forEach { entry ->
            val run = ModeFailure.run(entry.mode) { entry.listener.settle(settle) }
            if (run is ModeRun.Threw) log("[modes] ${run.said}\n")
        }
    }

    private fun observers(
        modes: DaemonModes,
        head: String?,
        caller: ModeCaller?,
    ): List<Pair<FoundMode, ModeTurnObserver>> = modes.catalog.modes.mapNotNull { mode ->
        val observer = mode.handler as? ModeTurnObserver ?: return@mapNotNull null
        if (!modes.state(mode, head, caller).on) return@mapNotNull null
        mode to observer
    }

    private fun evaluate(
        modes: DaemonModes,
        mode: FoundMode,
        observer: ModeTurnObserver,
        start: TurnLifecycleStart,
        caller: ModeCaller?,
    ): ModeTurnDecision {
        val identity = ModeTurnIdentity(
            sessionId = start.identity.sessionId,
            launchOwner = start.identity.launchOwner,
            head = start.identity.head,
            caller = caller,
            model = start.identity.model,
            kind = kind(start.kind),
        )
        val request = ModeTurnRequest(
            identity = identity,
            headers = emptyMap(),
            native = start.native?.let { ModeNativePrincipal(it.keyId, it.person, it.command) },
            launch = start.identity.launchOwner?.let(launch::find),
            store = modes.store(mode.name),
        )
        return answered(mode) {
            val prefixes = observer.observedHeaderPrefixes
            val headers = start.headers.filterKeys { LocalLaunchHeaders.observedHeader(it, prefixes) }
            observer.admit(request.copy(headers = headers))
        } ?: ModeTurnDecision.NotApplicable
    }

    /** What [mode]'s own code answers, or null once the log says it threw. */
    private fun <T> answered(mode: FoundMode, work: ModeWork<T>): T? =
        when (val run = ModeFailure.run(mode.name, work)) {
            is ModeRun.Done -> run.value
            is ModeRun.Threw -> {
                log("[modes] ${run.said}\n")
                null
            }
        }

    private fun kind(kind: TurnLifecycleKind): ModeTurnKind =
        if (kind == TurnLifecycleKind.NATIVE_CHAT) ModeTurnKind.NATIVE_CHAT else ModeTurnKind.MESSAGES

    private data class ModeListener(val mode: String, val listener: ModeTurnListener)

    private class Fanout(private val listeners: List<ModeListener>, private val log: LogSink) :
        TurnLifecycleObserver {
        override fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long) {
            val mode = if (transport == TurnTransport.WS) ModeTransport.WS else ModeTransport.HTTP
            val attempt = ModeUpstreamAttempt(mode, status, elapsedMs)
            listeners.forEach { each(it.mode) { it.listener.attempt(attempt) } }
        }

        override fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?) {
            val settled = ModeTurnSettle(
                outcome(outcome),
                usage?.let { ModeUsage(it.input, it.output, it.cacheRead, it.cacheCreation) },
            )
            listeners.forEach { each(it.mode) { it.listener.settle(settled) } }
        }

        override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
            listeners.forEach { each(it.mode) { it.listener.onToolSurfaceApplied(metrics) } }
        }

        override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
            listeners.forEach { each(it.mode) { it.listener.onDisallowedToolCall(mode) } }
        }

        private fun outcome(outcome: TurnLifecycleOutcome): ModeTurnOutcome = when (outcome) {
            TurnLifecycleOutcome.OK -> ModeTurnOutcome.OK
            TurnLifecycleOutcome.STOPPED -> ModeTurnOutcome.STOPPED
            TurnLifecycleOutcome.ERROR -> ModeTurnOutcome.ERROR
            TurnLifecycleOutcome.EMPTY -> ModeTurnOutcome.EMPTY
        }

        private fun each(mode: String, work: ModeWork<Unit>) {
            val run = ModeFailure.run(mode, work)
            if (run is ModeRun.Threw) log("[modes] ${run.said}\n")
        }
    }
}
