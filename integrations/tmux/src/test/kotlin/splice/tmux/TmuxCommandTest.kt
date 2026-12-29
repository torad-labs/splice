// WALLS for the one place splice runs a tmux client, against a REAL tmux server on this test's own socket
// (same reason as TmuxTerminalTest: the claim is about what tmux does, so a fake would only restate my belief).
package splice.tmux

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// why: how long a test waits for a real tmux to answer; a client answers in milliseconds, so ten seconds is a
// wedged call and not a slow one. The wait for the screen is a POLL against this deadline, never a sleep.
private const val DEADLINE_MS = 10_000L

// why: 100 rows of 999 cells is about 100 KB of screen, past the 64 KiB a pipe holds on Linux, so a reader that
// only starts after tmux exits cannot take it. Taller than the rows filled so the final marker has a row of its own.
private const val FILLED_ROWS = 100
private const val ROW_WIDTH = 999
private const val PANE_ROWS = 120

class TmuxCommandTest {
    @TempDir
    lateinit var tmp: Path

    private val socket: Path get() = tmp.resolve("tmux.sock")

    @AfterEach
    fun teardown() {
        TmuxCommand("tmux", socket, DEADLINE_MS).run(listOf("kill-server"))
    }

    @Test
    fun `a call reads its client's whole answer and ends with its deadline or its caller`() {
        aScreenBiggerThanAPipeIsReadWhole()
        aProcessLeftHoldingTheOutputDoesNotOutlastTheDeadline()
        anInterruptedCallerLeavesNoClientBehind()
    }

    /** What the console shows of a session whose screen is bigger than a pipe: all of it, not a failed read. */
    private fun aScreenBiggerThanAPipeIsReadWhole() {
        val tmux = TmuxCommand("tmux", socket, DEADLINE_MS)
        val row = "x".repeat(ROW_WIDTH)
        tmux.must(
            listOf(
                "new-session", "-d", "-s", "wide", "-x", ROW_WIDTH.toString(), "-y", PANE_ROWS.toString(), "--",
                "sh", "-c", "yes $row | head -n $FILLED_ROWS; echo END; cat",
            ),
        )

        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS)
        var screen = ""
        while (!screen.contains("END") && System.nanoTime() < until) {
            screen = tmux.must(listOf("capture-pane", "-p", "-t", "wide"))
        }

        assertTrue(screen.contains("END"), "the session's last line reached the screen that was read")
        assertEquals(FILLED_ROWS, screen.lines().count { it == row }, "every filled row came back whole")
    }

    /** `sh` stands in for a client here, since tmux cannot be told to hang: what is under test is how a call ends.
     *  Java closes an ended client's output itself when no read is waiting on it, so the call may have the whole
     *  answer; when one is, the process left behind holds it open and the deadline ends the call. */
    private fun aProcessLeftHoldingTheOutputDoesNotOutlastTheDeadline() {
        assertTimeoutPreemptively(Duration.ofMillis(DEADLINE_MS)) {
            try {
                assertEquals("started\n", TmuxCommand("sh", null, 500).run(listOf("-c", "sleep 30 & echo started")).out)
            } catch (late: IOException) {
                assertEquals("tmux -c did not answer within 500 ms", late.message)
            }
        }
    }

    private fun anInterruptedCallerLeavesNoClientBehind() {
        val started = tmp.resolve("client.pid")
        val script = "echo \$\$ > \"\$0.part\"; mv \"\$0.part\" \"\$0\"; exec sleep 60"
        val stalled = listOf("-c", script, started.toString())
        Executors.newSingleThreadExecutor().use { caller ->
            val call = caller.submit { TmuxCommand("sh", null, DEADLINE_MS * 3).run(stalled) }
            assertTrue(within { Files.exists(started) }, "the client started")
            val client = ProcessHandle.of(Files.readString(started).trim().toLong()).orElseThrow()

            call.cancel(true)

            assertTrue(within { !client.isAlive }, "the client is ended with the call")
        }
    }

    private fun within(holds: () -> Boolean): Boolean {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS)
        while (System.nanoTime() < until) if (holds()) return true
        return false
    }
}
