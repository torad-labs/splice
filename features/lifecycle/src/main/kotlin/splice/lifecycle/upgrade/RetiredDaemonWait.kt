// A whole restart of the unit stops every daemon its launcher runs, the one that handed over included. That daemon
// may still be finishing a compaction it kept, and it closed its control server when it handed over, so the reads
// CompactionWait takes from /api/heads show only the daemon that answers now.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

// why: a daemon that handed over finishes its answers for at most 15 minutes (RETIRED_FINISH_MS in :app), then stops.
private val FINISH_CAP = 15.minutes

/** Whether process [pid] still runs. */
internal fun interface ProcessAlive {
    operator fun invoke(pid: Long): Boolean
}

internal class HostProcessAlive : ProcessAlive {
    override fun invoke(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
}

internal class RetiredDaemonWait(
    private val output: TerminalOutput,
    private val alive: ProcessAlive = HostProcessAlive(),
    private val pollMs: Long = INFLIGHT_POLL_MS,
) {
    /** Returns once the daemon [before] has ended. Only a daemon that [answering] took over from is waited for: one
     *  that still answers itself is CompactionWait's, and with nobody answering a restart must not wait. */
    fun await(before: Long?, answering: Long?) {
        val retired = before?.takeIf { answering != null && it != answering } ?: return
        val start = TimeSource.Monotonic.markNow()
        var said = false
        while (alive(retired) && start.elapsedNow() < FINISH_CAP) {
            if (!said) output.line("splice: waiting for the previous daemon (pid $retired) to finish its answers")
            said = true
            Thread.sleep(pollMs)
        }
    }
}
