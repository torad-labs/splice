// NEW: the agent's call (docs/specs/harness.md, decisions 6 and 12). The head drains or stops: the work of every call
// the model made stops, and the turn goes on as today, with the model told the capability stopped. From then until the
// head runs again, a call is not worked at all. A head that hands over to the next daemon stops the same work, but for
// the tools that still answer then.
package splice.harness.threads

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import splice.harness.agent.Settled
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** The work of one call the model made, as it settles. */
internal fun interface CallWork {
    suspend operator fun invoke(): Settled
}

internal class AgentStops {
    private val phase = AtomicReference(Phase.WORKING)
    private val waits: MutableSet<Wait> = ConcurrentHashMap.newKeySet()

    /** Whether the head has stopped: no turn waits for a call's work from then on. */
    val stopped: Boolean get() = phase.get() == Phase.STOPPED

    /** The head stops: every call's work stops, and none is worked until [started]. */
    fun stop() {
        phase.set(Phase.STOPPED)
        end()
    }

    /** The head hands over: every call's work stops as on a [stop], but for a tool that outlives the hand-over. */
    fun retire() {
        phase.compareAndSet(Phase.WORKING, Phase.RETIRED)
        end()
    }

    fun started() {
        phase.set(Phase.WORKING)
    }

    /** What [work] comes to, stopped when the head stops first, or hands over first and [outlives] is false. */
    suspend fun raced(outlives: Boolean, work: CallWork): Settled {
        val wait = Wait(outlives)
        waits += wait
        if (over(wait)) wait.ended.complete(Unit)
        return try {
            coroutineScope {
                val done = async { work() }
                val stopped = async { wait.ended.await() }
                try {
                    select<Settled> {
                        done.onAwait { it }
                        stopped.onAwait { Settled.Stopped }
                    }
                } finally {
                    done.cancel()
                    stopped.cancel()
                }
            }
        } finally {
            waits -= wait
        }
    }

    private fun end() {
        waits.filter(::over).forEach { it.ended.complete(Unit) }
    }

    private fun over(wait: Wait): Boolean = when (checkNotNull(phase.get())) {
        Phase.STOPPED -> true
        Phase.RETIRED -> !wait.outlives
        Phase.WORKING -> false
    }

    private enum class Phase { WORKING, RETIRED, STOPPED }

    /** One call at work: whether it goes on past a hand-over, and what ends it early. */
    private data class Wait(val outlives: Boolean, val ended: CompletableDeferred<Unit> = CompletableDeferred())
}
