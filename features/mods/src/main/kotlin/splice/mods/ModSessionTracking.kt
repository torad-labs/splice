package splice.mods

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splice.mods.handover.ModHandoverStarts
import splice.mods.sessions.ModLaunches
import splice.mods.sessions.ModSessionTracker
import splice.upstream.codemode.ProcessDispatchers

private const val HISTORY_STOP_MS = 500L // why: a blocked history read cannot hold the daemon lock

/** The control listener opens first. A Bun host can subscribe once the old pairs have been recovered. */
public class ModSessionTracking(
    private val scope: CoroutineScope,
    private val presence: StateFlow<Boolean>,
    private val sessions: ModSessionTracker,
    private val launches: ModLaunches,
    public val starts: ModHandoverStarts,
) {
    public val ready: CompletableDeferred<Unit> = CompletableDeferred()
    private var work: Job? = null
    private var stopped = false

    init {
        sessions.follow(presence)
    }

    @Synchronized
    public fun start() {
        if (stopped) return
        work = scope.launch(ProcessDispatchers().io()) {
            val confirmations = async(start = CoroutineStart.UNDISPATCHED) { starts.await() }
            try {
                launches.restore()
                presence.collectLatest { installed ->
                    if (installed) {
                        if (!ready.isCompleted) {
                            sessions.restore(launches, confirmations.await())
                            ready.complete(Unit)
                        }
                        sessions.sweep()
                    }
                }
            } finally {
                ready.complete(Unit)
            }
        }
    }

    public suspend fun stop() {
        sessions.stop()
        val history = fence()
        history?.cancel()
        withTimeoutOrNull(HISTORY_STOP_MS) { history?.join() }
        ready.complete(Unit)
    }

    @Synchronized
    private fun fence(): Job? {
        stopped = true
        return work
    }
}
