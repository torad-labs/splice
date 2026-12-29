// The hold at the head: the wait and the resources around it (failure-handling slice 8).
package splice.head.hold.resources

import splice.core.failure.FailureCause
import splice.core.failure.Recovery
import splice.core.failure.WaitLine
import splice.core.memory.HeapOwnerState
import splice.core.util.WallClock
import splice.head.hold.HeldTurn
import splice.head.turn.TurnState
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.Probes
import java.time.Instant

/** One turn's hold at its head: the [held] place among its login's turns, its [surfaces], and its [wall]. */
internal class TurnHold(
    private val held: HeldTurn,
    private val surfaces: HoldSurfaces,
    private val wall: SessionWall,
    private val wallClock: WallClock,
    /** What the heap budget charges the request the turn keeps in memory while it waits. */
    private val heapBytes: KeptBytes,
) {
    private val words = HoldWords()

    fun wallLeftMs(): Long = wall.holdLeftMs()

    suspend fun hold(ask: HoldAsk): HoldEnd {
        val soft = ask.probes == Probes.SOFT_LIFT || ask.probes == Probes.RETRY_AFTER
        surfaces.terminal.recovering(WaitLine(ask.cause, Recovery.Hold(ask.until, soft)))
        surfaces.terminal.holding(true)
        val now = wallClock()
        val left = wall.holdLeftMs()
        val wallEndMs = if (left == Long.MAX_VALUE) Long.MAX_VALUE else now + left
        surfaces.slot.yieldPermit()
        surfaces.watchdog.holdStarted()
        try {
            val end = waited(ask, wallEndMs)
            // The cap stays paused until the turn holds a permit again. Retaking it waits in the queue like any
            // request, unbounded, and a turn queued there sends nothing: its cap counting that wait cancelled resumed
            // turns that never reached the upstream, which a fresh request (its watchdog made after admission) never
            // risks.
            if (end == HoldEnd.RESUME || end == HoldEnd.LOGIN_JOINED) surfaces.slot.retakePermit()
            return end
        } finally {
            surfaces.watchdog.holdEnded()
        }
    }

    private suspend fun waited(ask: HoldAsk, wallEndMs: Long): HoldEnd {
        surfaces.lease?.state(HeapOwnerState.QUEUED)
        try {
            // The console lists the turn as held once a try-now can reach it, from among its login's holds; listed
            // before that, a try-now sent on the console's word found nothing held (PR 450's review, round 2).
            return held.hold(ask, wallEndMs, surfaces.lost) { listed(ask) }
        } finally {
            surfaces.lease?.state(HeapOwnerState.ACTIVE)
            surfaces.terminal.holding(false)
            surfaces.liveTurns.quiet(surfaces.slot)
            surfaces.liveTurns.state(surfaces.slot, TurnState.Running)
        }
    }

    /** The turn is listed as held, and says on its session's status line what it waits for, dated from when the wait
     *  began, through the same piece a capability's hold says it (docs/specs/harness.md, decision 8). */
    private fun listed(ask: HoldAsk) {
        val state = heldState(ask)
        surfaces.liveTurns.state(surfaces.slot, state)
        surfaces.liveTurns.says(surfaces.slot, words.of(state), HOLD_COLOR, ask.heldSinceMs)
    }

    private fun heldState(ask: HoldAsk): TurnState.Held = TurnState.Held(
        until = ask.until,
        cause = when (ask.probes) {
            Probes.CREDIT -> "credit"
            Probes.FIRM, Probes.SOFT_LIFT, Probes.UNSTATED, Probes.NONE, Probes.RETRY_AFTER ->
                if (ask.cause is FailureCause.Provider.Overloaded) "overload" else "limit"
        },
        login = ask.login,
        since = Instant.ofEpochMilli(ask.heldSinceMs),
        heapBytes = heapBytes(),
    )
}
