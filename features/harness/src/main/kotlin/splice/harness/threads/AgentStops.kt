// A handover closes admission, not the calls the model already made (docs/specs/harness.md, decisions 6 and 12).
package splice.harness.threads

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import splice.harness.agent.AgentTool
import splice.harness.agent.Settled

/** The work of one call the model made, as it settles. */
internal fun interface CallWork {
    suspend operator fun invoke(): Settled
}

internal class AgentStops {
    /** A head restart gives new calls their own stop signal. Old calls still see the stop that ended their run. */
    private class Run {
        @Volatile var retired = false
        val end = CompletableDeferred<Settled.Stopped>()
    }

    @Volatile private var current = Run()

    val stopped: Boolean get() = current.end.isCompleted

    fun stop() {
        current.end.complete(Settled.Stopped("The head stopped waiting for this tool. $CHECK_EFFECT"))
    }

    fun expire() {
        current.end.complete(Settled.Stopped("The handover deadline expired waiting for this tool. $CHECK_EFFECT"))
    }

    fun retire() {
        current.retired = true
    }

    fun started() {
        current = Run()
    }

    /** Decide admission before invoking any hook or worker. Once admitted, race only a stop or the deadline,
     *  not retirement: even a call without a result yet may already have changed something. */
    suspend fun raced(tool: AgentTool, work: CallWork): Settled {
        val run = current
        if (run.end.isCompleted) return Settled.Stopped("The head stopped before this call started.")
        if (run.retired && !tool.acceptsAfterHandOver) {
            return Settled.Stopped("This call did not start because the daemon handed over to its successor.")
        }
        return coroutineScope {
            val done = async(start = CoroutineStart.UNDISPATCHED) { work() }
            try {
                select {
                    done.onAwait { it }
                    run.end.onAwait { it }
                }
            } finally {
                done.cancel()
            }
        }
    }
}

private const val CHECK_EFFECT = "The call may have taken effect. Check its status before repeating it."
