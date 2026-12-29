// NEW (JW-08): the `splice logs` verb — daemon-independent (pure LogFileSource read), provider
// filtering, tail bounding, missing-file tolerance. Every remediation path ends at daemon.log;
// before this there was no CLI verb to reach it.
package splice.diagnostics.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LogsCommandTest {

    private val errors = mutableListOf<String>()

    private fun capture(env: Map<String, String?>, args: List<String>): Pair<Boolean, String> {
        val printed = mutableListOf<String>()
        val command = LogsCommand(TerminalOutput { printed += it }, TerminalOutput { errors += it })
        return command.logs(args) { env[it] } to printed.joinToString("\n")
    }

    private fun stateEnv(tmp: Path): Map<String, String?> {
        val state = Files.createDirectories(tmp.resolve("state"))
        Files.createDirectories(state.parent.resolve("logs"))
        return mapOf("CLAUDEX_STATE_DIR" to state.toString())
    }

    private fun writeLog(tmp: Path, vararg lines: String) {
        val logs = Files.createDirectories(tmp.resolve("logs"))
        Files.writeString(logs.resolve("daemon.log"), lines.joinToString("") { "$it\n" })
    }

    @Test
    fun `tail returns the last N lines`(@TempDir tmp: Path) {
        val env = stateEnv(tmp)
        writeLog(tmp, *(1..10).map { "[claudex] line $it" }.toTypedArray())
        val (ok, out) = capture(env, listOf("--tail", "3"))
        assertTrue(ok)
        assertEquals(listOf("[claudex] line 8", "[claudex] line 9", "[claudex] line 10"), out.trim().lines())
    }

    @Test
    fun `the provider filter restricts to one provider's lines`(@TempDir tmp: Path) {
        val env = stateEnv(tmp)
        writeLog(tmp, "[codex] mine", "[grok] theirs", "[codex] mine too")
        val (ok, out) = capture(env, listOf("--provider", "codex"))
        assertTrue(ok)
        assertEquals(listOf("[codex] mine", "[codex] mine too"), out.trim().lines())
    }

    @Test
    fun `a missing daemon_log says so and exits 0, never an error`(@TempDir tmp: Path) {
        val env = stateEnv(tmp) // logs dir exists but no daemon.log written
        val (ok, out) = capture(env, emptyList())
        assertTrue(ok, "a fresh install with no logs is not a failure")
        assertTrue(out.contains("does not exist yet; the daemon creates it when it starts"), out)
    }

    @Test
    fun `an unknown option fails with usage`(@TempDir tmp: Path) {
        val (ok, out) = capture(stateEnv(tmp), listOf("--bogus"))
        assertTrue(!ok)
        assertEquals("", out)
        val said = errors.single()
        assertTrue("--bogus" in said && "usage: splice logs" in said, said)
    }

    // V4-309: a flag is never a value. `--head --help` once read the log for a head named "--help".
    @Test
    fun `a flag in a value slot fails with usage`(@TempDir tmp: Path) {
        writeLog(tmp, "[codex] one")
        val ran = listOf(listOf("--provider", "--help"), listOf("--provider", "-h"), listOf("--tail", "--follow"))
            .filter { capture(stateEnv(tmp), it).first }
        assertEquals(emptyList<List<String>>(), ran, "argv logs ran with a flag taken as a value")
    }
}

// DR-100: --follow must print the DELTA, not the 20-line tail snapshot — the snapshot repeated
// up to 19 already-shown lines per new line and silently dropped any burst over 20 lines inside
// one poll (exactly the error-storm lines being watched). Drives LogFollow a poll at a time, and the
// verb itself where the poll loop matters.
class LogsFollowDeltaTest {

    private val shown = mutableListOf<String>()

    private fun follow(log: Path, tag: String? = null) =
        LogFollow(log, LogFileSource(log, tag), TerminalOutput { shown.addAll(it.lines()) })

    /** What [follow] prints for one poll. */
    private fun polled(follow: LogFollow): List<String> {
        shown.clear()
        follow.poll()
        return shown.toList()
    }

    private fun append(log: Path, text: String) =
        Files.writeString(log, text, java.nio.file.StandardOpenOption.APPEND)

    @org.junit.jupiter.api.Test
    fun `a follow poll prints each new line exactly once`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "old 1\nold 2\nold 3\n")
        val follow = follow(log).also { it.start(2) }
        assertEquals(listOf("old 2", "old 3"), shown)
        append(log, "new 1\nnew 2\n")
        assertEquals(listOf("new 1", "new 2"), polled(follow), "already-shown lines must not repeat")
        assertEquals(emptyList<String>(), polled(follow))
    }

    @org.junit.jupiter.api.Test
    fun `a 25-line burst inside one poll surfaces all 25 lines`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "seed\n")
        val follow = follow(log).also { it.start(1) }
        val burst = (1..25).joinToString("") { "storm $it\n" }
        append(log, burst)
        assertEquals((1..25).map { "storm $it" }, polled(follow), "no line of the burst may drop")
        // A log that is empty when the follow starts is a start like any other.
        following(tmp.resolve("empty"), "") { empty, lines ->
            append(empty, burst)
            assertEquals((1..25).map { "storm $it" }, lines.take(25))
        }
    }

    /** Runs `splice logs --follow` over a log that starts as [first], and hands [block] the log and the lines it
     *  prints, each waited for. */
    private fun following(root: Path, first: String, block: (Path, Printed) -> Unit) {
        val state = Files.createDirectories(root.resolve("state"))
        val log = Files.createDirectories(root.resolve("logs")).resolve("daemon.log")
        Files.writeString(log, first)
        val printed = Printed()
        val command = LogsCommand(TerminalOutput { printed.lines.addAll(it.lines()) }, TerminalOutput { })
        val follow = Thread { command.logs(listOf("--follow")) { mapOf("CLAUDEX_STATE_DIR" to "$state")[it] } }
        // The interrupt below ends it, and how the verb leaves on one is not this test's question.
        follow.setUncaughtExceptionHandler { _, _ -> }
        follow.isDaemon = true
        follow.start()
        try {
            // Asleep between two polls: it has read where the log ends.
            while (follow.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
            printed.take(first.lines().count { it.isNotEmpty() })
            block(log, printed)
        } finally {
            follow.interrupt()
            follow.join()
        }
    }

    private class Printed {
        val lines = LinkedBlockingQueue<String>()

        /** The next [count] lines, or those that came before the follow went quiet for several polls. */
        fun take(count: Int): List<String> = generateSequence { lines.poll(3, TimeUnit.SECONDS) }.take(count).toList()
    }

    @org.junit.jupiter.api.Test
    fun `a torn final line waits for its newline instead of printing half`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "seed\n")
        val follow = follow(log).also { it.start(1) }
        append(log, "torn-half")
        assertEquals(emptyList<String>(), polled(follow), "an incomplete line must not print")
        append(log, "-done\n")
        assertEquals(listOf("torn-half-done"), polled(follow))
        // New lines the follow may not read are said once, and arrive when it may.
        following(tmp.resolve("denied"), "shown\n") { denied, lines ->
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("-w-------"))
            append(denied, "hidden\n")
            val said = lines.take(2)
            assertEquals(1, said.size, "$said")
            assertTrue("unreadable" in said.single(), said.single())
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("rw-------"))
            assertEquals(listOf("hidden"), lines.take(1))
        }
    }

    @org.junit.jupiter.api.Test
    fun `the head filter rides the delta path`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "[claudex] seed\n")
        val follow = follow(log, "[claudex]").also { it.start(1) }
        append(log, "[claudex] mine\n[claude-grok] theirs\n[claudex] mine too\n")
        assertEquals(listOf("[claudex] mine", "[claudex] mine too"), polled(follow))
    }

    // DR-135: the discontinuity path printed source.tail() but adopted the SIZE STAT taken before
    // that read. readTail withholds a torn final line, so the baseline advanced past bytes the
    // operator never saw and the line's HEAD was lost forever — the next poll printed a bare
    // remnant. Torn tails are reachable on every --follow start, not just a roll: persistentLogger
    // writes through an 8 KB BufferedWriter, so any longer line reaches disk in several write(2)
    // calls. The baseline must come from the same read as the text.
    @org.junit.jupiter.api.Test
    fun `a discontinuity re-baselines to what was printed, not the size stat`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, (1..30).joinToString("") { "gen1 $it\n" })
        val follow = follow(log).also { it.start(1) }
        Files.writeString(log, "gen2 a\ngen2 b\ngen2 c-par") // roll, writer caught mid-line
        assertEquals(listOf("gen2 a", "gen2 b"), polled(follow), "the torn line is withheld, as DR-100 requires")

        append(log, "tial\n")
        assertEquals(
            listOf("gen2 c-partial"),
            polled(follow),
            "the finished line arrives WHOLE — pre-fix the baseline had eaten its head and printed a bare 'tial'",
        )
        // A roll whose new log is already as long as the old one is still a roll.
        following(tmp.resolve("rolled"), "generation one\n") { current, lines ->
            Files.move(current, current.resolveSibling("daemon.log.1"))
            Files.writeString(current, "generation two\n")
            assertEquals(listOf("generation two"), lines.take(1))
        }
    }

    // DR-138: a line longer than LOG_TAIL_BYTES left the window with no newline, so consumed was 0,
    // followPoll returned its baseline unchanged, and every later poll re-read the identical 1 MiB
    // forever — a PERMANENT freeze losing every subsequent line, twice a second, silently. Skipping
    // one over-long line is the never-below-status-quo trade, and the skip is announced in-band.
    @org.junit.jupiter.api.Test
    fun `a line longer than the tail window does not wedge --follow`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "seed\n")
        val follow = follow(log).also { it.start(1) }
        val giant = "x".repeat(LOG_TAIL_BYTES + 10) // one line, longer than the whole read window
        append(log, giant + "\nafter the giant\n")

        val skip = polled(follow).single()
        assertTrue(skip.contains("exceeds"), "the skip is announced in-band rather than leaving a silent gap: $skip")

        val rest = polled(follow)
        // Exact, not `contains`: the first fix consumed only the window, so the next poll started
        // MID-LINE and emitted the giant's remaining bytes as a fake standalone line before this
        // one. The over-long line must be skipped WHOLE — no fragment may leak.
        assertEquals(
            listOf("after the giant"),
            rest,
            "only the following line may appear — no tail fragment of the skipped one: $rest",
        )
    }

    // DR-135 (review 2026-08-31): the --follow START, the shape the row actually names. The first
    // fix repaired only the discontinuity branch, while logs() printed tail() and then
    // independently stat'd Files.size — the same stat-versus-read split one level up,
    // reached on every --follow start against a torn tail rather than only on a roll.
    @org.junit.jupiter.api.Test
    fun `the follow start baselines from what it printed, not a size stat`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "shown\ntorn-head") // writer caught mid-line, codex's repro shape
        val follow = follow(log).also { it.start(50) }
        assertEquals(listOf("shown"), shown, "the torn line is withheld at the start too")

        append(log, "-done\n")
        assertEquals(
            listOf("torn-head-done"),
            polled(follow),
            "the finished line arrives WHOLE — pre-fix the start baseline had eaten its head and " +
                "printed a bare '-done'",
        )
    }
}
