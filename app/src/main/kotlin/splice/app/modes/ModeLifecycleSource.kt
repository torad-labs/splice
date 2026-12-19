// NEW: modes' per-request turn observation adapter (modes/README.md, "Turn observation"). Maps splice's core
// lifecycle facts onto modes on for the request's head and caller, and fans every attempt, settle and tool-surface
// event back to the listeners those modes began.
package splice.app.modes

import splice.core.client.LocalLaunchHeaders
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.turn.TurnLifecycleKind
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.core.turn.UpstreamTransport
import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeLaunchInfo
import splice.modes.api.ModeNativePrincipal
import splice.modes.api.ModeTransport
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
internal fun interface ModeLaunchLookup {
    fun find(owner: String): ModeLaunchInfo?
}

internal class ModeLifecycleSource(
    private val modesNow: ModesNow,
    private val launch: ModeLaunchLookup,
    private val log: LogSink = LogSink {},
) : TurnLifecycleSource {
    override fun begin(start: TurnLifecycleStart): TurnLifecycleObserver? {
        val modes = modesNow.held() ?: return null
        val caller = ModeCaller.entries.firstOrNull { it.wire == start.identity.caller }
        val observed = observers(modes, start.identity.head, caller)
        if (observed.isEmpty()) return null
        val listeners = observed.mapNotNull { (mode, observer) -> listen(modes, mode, observer, start, caller) }
        return if (listeners.isEmpty()) null else Fanout(listeners, log)
    }

    private fun observers(
        modes: DaemonModes,
        head: String?,
        caller: ModeCaller?,
    ): List<Pair<FoundMode, ModeTurnObserver>> = modes.catalog.modes.mapNotNull { mode ->
        val observer = mode.handler as? ModeTurnObserver ?: return@mapNotNull null
        if (!on(modes, mode, head, caller)) return@mapNotNull null
        mode to observer
    }

    private fun listen(
        modes: DaemonModes,
        mode: FoundMode,
        observer: ModeTurnObserver,
        start: TurnLifecycleStart,
        caller: ModeCaller?,
    ): ModeListener? {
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
            headers = start.headers.filterKeys { LocalLaunchHeaders.lifecycleHeader(it) },
            native = start.native?.let { ModeNativePrincipal(it.keyId, it.person, it.command) },
            launch = start.identity.launchOwner?.let(launch::find),
            store = modes.store(mode.name),
        )
        return when (val run = ModeFailure.run(mode.name) { observer.begin(request) }) {
            is ModeRun.Done -> run.value?.let { ModeListener(mode.name, it) }
            is ModeRun.Threw -> {
                log("[modes] ${run.said}\n")
                null
            }
        }
    }

    private fun kind(kind: TurnLifecycleKind): ModeTurnKind =
        if (kind == TurnLifecycleKind.NATIVE_CHAT) ModeTurnKind.NATIVE_CHAT else ModeTurnKind.MESSAGES

    private fun on(modes: DaemonModes, mode: FoundMode, head: String?, caller: ModeCaller?): Boolean =
        if (head != null) modes.state(mode, head, caller).on else modes.everyHead(mode, caller).on

    private data class ModeListener(val mode: String, val listener: ModeTurnListener)

    private class Fanout(private val listeners: List<ModeListener>, private val log: LogSink) :
        TurnLifecycleObserver {
        override fun upstream(transport: UpstreamTransport, status: Int?, elapsedMs: Long) {
            val mode = if (transport == UpstreamTransport.WS) ModeTransport.WS else ModeTransport.HTTP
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
