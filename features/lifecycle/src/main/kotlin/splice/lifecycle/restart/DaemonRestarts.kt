// NEW: V4-220 item 3 (2026-09-25) — the ONE decision every restart the daemon takes on goes through:
// the console's restart button (DaemonRoutes) and a console add's save. It was DaemonRoutes' own code
// until the add needed the same answer, and a second copy of it is how one of the two would come to
// skip the compaction wait or drain a daemon nothing brings back.
//
// The order: a next daemon that would refuse to boot refuses the restart, whoever asked for it; an unwired
// supervision probe refuses; a supervised daemon drains under its unit, while an unsupervised daemon arms one
// detached successor before taking the drain. Both routes then wait for a compaction in flight or answer that the
// caller may drain.
package splice.lifecycle.restart

import splice.core.topology.SwitchedOff

/** Why a restart was not taken on: the fixes differ, so the answers do too. */
public enum class RestartRefusal {
    /** The next daemon would refuse to boot on splice.toml or on the sockets systemd holds for it. */
    NEXT_WOULD_NOT_BOOT,

    /** A wiring gap in this daemon: nothing tells it how it was started. */
    UNWIRED,

    /** Nothing would bring this daemon back. */
    STAYS_DOWN,
}

/** Whether a restart the daemon was asked to take on was taken on. */
public sealed class RestartTaken {
    /** Not taken, and no drain requested. */
    public data class Refused(
        val reason: String,
        val why: RestartRefusal,
        val losing: List<SwitchedOff> = emptyList(),
    ) : RestartTaken()

    /** Taken on, in [phase]: [RestartPhase.Draining] means the CALLER requests the drain once its
     *  own answer is written; [RestartPhase.Waiting] means the wait requests it later. */
    public data class Accepted(val phase: RestartPhase) : RestartTaken()
}

public class DaemonRestarts(
    private val restart: RestartAfterCompactions,
    private val successor: DaemonSuccessor? = null,
    private val configCheck: RestartConfigCheck = RestartConfigCheck { null },
) {
    private val lock = Any()
    private var successorArmed = false

    /** Takes a restart on; [now] skips the compaction wait, [waitAll] waits for every compaction even when the
     *  daemon [handsOver]. */
    public fun take(
        now: Boolean,
        shutdown: ShutdownDaemon,
        supervised: DaemonSupervised?,
        waitAll: Boolean = false,
        handsOver: Boolean = false,
        agreed: Set<String> = emptySet(),
    ): RestartTaken {
        configCheck.check(agreed)?.let { return it }
        return synchronized(lock) {
            when {
                supervised == null -> RestartTaken.Refused(RESTART_SUPERVISION_UNWIRED, RestartRefusal.UNWIRED)
                supervised() -> RestartTaken.Accepted(restart.request(now, shutdown, waitAll, handsOver))
                successor == null -> RestartTaken.Refused(RESTART_UNSUPERVISED, RestartRefusal.STAYS_DOWN)
                !successorArmed && !successor.start() -> RestartTaken.Refused(
                    "could not arm a detached restart; the daemon remains up",
                    RestartRefusal.STAYS_DOWN,
                )
                else -> {
                    successorArmed = true
                    RestartTaken.Accepted(restart.request(now, shutdown, waitAll, handsOver = false))
                }
            }
        }
    }

    /** Where a restart taken on stands. */
    public fun phase(): RestartPhase = restart.phase()
}
