// NEW (V4-74): the STOP LADDER, pinned as ONE ORDERING because raising a single link is DEAD CODE.
//
// The daemon's stop is a stack of nested deadlines, innermost first — each one cancels everything
// below it, so a link raised without the ones above it is not a longer stop, it is an unchanged one
// with a bigger number in it. That is exactly how this row's bug survived: DEFAULT_STOP_DRAIN_MS and
// HEAD_STOP_BUDGET_MS were the only two the report named, and raising them alone would have done
// nothing, because Main's cooperative cap cancels the head stop at 8s and the CLI's graceful rung
// gives up at 11s. The whole ladder had to move together.
//
// MEASURED REASON the innermost link had to grow: a restart cancelled every in-flight turn, and the
// operator's deepseek turns run 7 to 16s.
//
// The drain figure itself lives in :features-turns (DEFAULT_STOP_DRAIN_MS), which this module cannot
// import, so it appears here as the documented bound the head budget must clear and is pinned at
// its source by HeadServerStopDrainTest. Two tests, one ladder, each half checked where it is
// visible — and if either number moves wrongly, ONE of the two reds. The CLI's three rungs are read
// from their declarations in features/lifecycle through its StopRungPolls fixture, so a rung that moves
// below the halt floor reds HERE, where both sides of the ordering are visible.
package splice.app.cli.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.DaemonProcess
import splice.app.DaemonStopBudgets
import splice.app.RETIRED_FINISH_MS
import splice.app.STOP_DEADLINE_MS
import splice.app.TEARDOWN_TAIL_GRACE_MS
import splice.app.daemon.LOCK_POLL_INTERVAL_MS
import splice.app.daemon.LOCK_WAIT_POLLS
import splice.app.head.HEAD_STOP_BUDGET_MS
import splice.lifecycle.StopRungPolls

class DaemonStopBudgetTest {

    /** The innermost link, owned by :features-turns's HeadServer: 0 since Oct 29, 2026, when a restart stopped waiting
     *  for running turns. Kept in step with that constant by HeadServerStopDrainTest, which asserts the takeover's
     *  time where it is declared. */
    private val drainMs = 0L

    /** The host unit's TimeoutStopSec (75s, under systemd's 90s default): the outer bound nothing in this
     *  process may reach. */
    private val systemdBoundMs = 75_000L

    private val haltFloorMs = STOP_DEADLINE_MS + TEARDOWN_TAIL_GRACE_MS

    /** The lock poll's interval (DaemonLockWait), the one this module declares;
     *  the rungs below are computed from it. */
    private val pollMs = LOCK_POLL_INTERVAL_MS
    private val lockWaitMs = LOCK_WAIT_POLLS * pollMs

    /** The CLI's rungs, owned by features/lifecycle since LAYOUT-01 (DaemonStop's graceful and SIGTERM
     *  polls, DaemonLaunch's startup budget), each computed from the count its verb polls against. */
    private val gracefulRungMs = StopRungPolls.GRACEFUL * pollMs
    private val spawnerMs = StopRungPolls.STARTUP * pollMs
    private val sigtermRungMs = StopRungPolls.SIGTERM * pollMs

    @Test
    fun `the stop ladder descends from systemd to the drain, every link inside the next`() {
        assertTrue(
            drainMs < HEAD_STOP_BUDGET_MS,
            "the drain ($drainMs) must sit INSIDE the head budget ($HEAD_STOP_BUDGET_MS): " +
                "the drain owns the wait, so a budget below it cancels the very drain it exists for",
        )
        assertTrue(
            HEAD_STOP_BUDGET_MS < STOP_DEADLINE_MS,
            "the head budget ($HEAD_STOP_BUDGET_MS) must sit inside Main's cooperative cap " +
                "($STOP_DEADLINE_MS), or the cap cancels the head stop mid-drain",
        )
        assertTrue(
            STOP_DEADLINE_MS < haltFloorMs,
            "the cooperative cap must sit below its own halt floor by the grace window",
        )
        assertTrue(
            haltFloorMs < gracefulRungMs,
            "the halt floor ($haltFloorMs) must sit inside the CLI's graceful rung ($gracefulRungMs), " +
                "or a bounded stop is mistaken for a hung one and SIGTERM lands mid-tail",
        )
        assertTrue(
            gracefulRungMs < systemdBoundMs,
            "the CLI rung ($gracefulRungMs) must stay inside the unit's TimeoutStopSec " +
                "($systemdBoundMs), which is the only bound this process cannot raise",
        )
    }

    /** The two polls that ALIAS the floor rather than sitting inside it, so a new daemon outwatts
     *  the old one's whole teardown instead of racing a daemon that is still serving. */
    @Test
    fun `the lock wait and the spawner both outlast the floor a restart has to wait for`() {
        assertEquals(
            haltFloorMs,
            lockWaitMs,
            "the lock poll IS the old daemon's teardown floor: a new daemon that gave up sooner " +
                "would race a process still draining in-flight turns",
        )
        assertTrue(
            spawnerMs > lockWaitMs,
            "the spawner's budget ($spawnerMs) must outlast the lock wait ($lockWaitMs), or it " +
                "reports a failure for a restart that is working",
        )
        assertTrue(
            sigtermRungMs > haltFloorMs,
            "the SIGTERM rung ($sigtermRungMs) must wait past the halt floor ($haltFloorMs), " +
                "which is the whole reason it is longer than the graceful rung",
        )
    }

    @Test
    fun `stop deadline and retired finish budget scale with server drain_seconds without altering the zero default`() {
        assertEquals(STOP_DEADLINE_MS, DaemonStopBudgets.stopDeadlineMs(0))
        assertEquals(RETIRED_FINISH_MS, DaemonStopBudgets.retiredFinishMs(0))

        for (drainSeconds in listOf(30, 300, 900, 1800)) {
            val drainMs = drainSeconds * 1_000L
            val cap = DaemonStopBudgets.stopDeadlineMs(drainSeconds)
            assertTrue(
                drainMs + HEAD_STOP_BUDGET_MS < cap,
                "for drain_seconds=$drainSeconds, cap ($cap) must clear drain ($drainMs) + " +
                    "HEAD_STOP_BUDGET_MS ($HEAD_STOP_BUDGET_MS) so neither server drain nor head stop is cut",
            )
            val finish = DaemonStopBudgets.retiredFinishMs(drainSeconds)
            assertTrue(
                finish >= maxOf(RETIRED_FINISH_MS, drainMs),
                "retired finish budget ($finish) must cover both default ($RETIRED_FINISH_MS) and drain ($drainMs)",
            )
        }
        assertEquals(1_800_000L, DaemonStopBudgets.retiredFinishMs(1800))
    }

    /** V4-74's other half: the daemon's ordered stop is the ONLY shutdown owner. Ktor registers its
     *  own JVM hook per engine, and it is disabled by a system property read ONCE at class-init —
     *  so this seams the boot call rather than racing hooks, and the ORDERING half (armed before the
     *  first engine exists) is structural: armShutdownOwnership is the first statement of
     *  runDaemon, ahead of the lock, the topology read and every engine. */
    @Test
    fun `the boot seam disables ktor's own shutdown hook`() {
        System.clearProperty("io.ktor.server.engine.ShutdownHook")
        DaemonProcess().armShutdownOwnership()
        assertEquals(
            "false",
            System.getProperty("io.ktor.server.engine.ShutdownHook"),
            "without this the engine's hook runs concurrently with the ordered stop and disposes the " +
                "application scope, which is what tore in-flight turns after content",
        )
    }
}
