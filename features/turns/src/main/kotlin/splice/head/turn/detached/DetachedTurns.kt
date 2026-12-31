// NEW 2026-11-12 (#525): the turns a head drives off their client's call, so a retiring head can tell which to finish.
package splice.head.turn.detached

import kotlinx.coroutines.Job
import splice.core.perf.PerfKeys
import splice.core.util.LogSink
import splice.head.turn.TurnDrive
import splice.head.turn.TurnInputs
import splice.head.turn.review.AUTO_MODE_REVIEW
import splice.head.turn.review.SIDE_REQUEST
import java.util.concurrent.ConcurrentHashMap

/**
 * A compaction, and every collect turn with a session, runs on the head's detached scope and not on its client's
 * call, so a client that hangs up does not end it ([DetachedCompaction]). A head stop cancels that scope's children
 * together. A retiring head did the same, which cut the very turns a retire exists to keep: on Nov 12, 2026 a restart
 * cancelled a compaction 77 seconds into its answer, and the client's retry took 402 seconds.
 */
internal class DetachedTurns {
    private val running = ConcurrentHashMap<Job, TurnDrive>()

    /** [job] drives [drive] off its call from here until it ends. */
    fun track(job: Job, drive: TurnDrive) {
        running[job] = drive
        job.invokeOnCompletion { running.remove(job) }
    }

    /** Ends any already-detached drive on the same `(sessionId, agentId)` thread once that thread moves on to a new
     *  upstream turn that did not match a held replay, freeing per-conversation turn locks and sockets immediately. */
    fun supersede(inputs: TurnInputs, providerKey: String, log: LogSink): Int {
        val sessionId = supersedingSession(inputs) ?: return 0
        val agentId = inputs.harness?.agentId
        return running.entries.count { (job, drive) ->
            val superseded = matchesDetachedThread(drive, sessionId, agentId) && running.remove(job, drive)
            if (superseded) cancelSuperseded(job, drive, providerKey, log)
            superseded
        }
    }

    private fun supersedingSession(inputs: TurnInputs): String? {
        if (inputs.slot.harness?.ownsThread == false) return null
        val meta = inputs.built.meta
        if (!meta.compact && isAside(inputs)) return null
        return meta.scope.sessionId?.takeIf { it.isNotBlank() }
    }

    private fun isAside(inputs: TurnInputs): Boolean =
        inputs.perf.count(SIDE_REQUEST) > 0L || inputs.perf.count(AUTO_MODE_REVIEW) > 0L

    private fun matchesDetachedThread(drive: TurnDrive, sessionId: String, agentId: String?): Boolean {
        if (!drive.channel.detached.get()) return false
        return drive.meta.scope.sessionId == sessionId && drive.inputs.harness?.agentId == agentId
    }

    private fun cancelSuperseded(job: Job, drive: TurnDrive, providerKey: String, log: LogSink) {
        val what = if (drive.meta.compact) "compaction" else "non-stream turn"
        val who = drive.sessionTag()?.let { "session $it" } ?: "session"
        log("[$providerKey] ending superseded detached $what ($who): session moved on\n")
        job.cancel()
    }

    /** A retiring head ends the ones it will not finish. One whose client is gone has no stream left to finish for,
     *  and the retry its client sends reaches the next daemon. One whose upstream has not begun answering is cut as
     *  any such turn is ([splice.head.turn.TurnOneDrive.retireActive]). One that is answering a client still
     *  connected runs to its end. Answers how many it ended that were answering: the head had counted those among
     *  the turns it keeps. */
    fun retire(): Int = running.entries.count { (job, drive) ->
        val answering = drive.perf.hasMark(PerfKeys.FIRST_BYTE)
        val ends = drive.channel.detached.get() || !answering
        if (ends) job.cancel()
        ends && answering
    }
}
