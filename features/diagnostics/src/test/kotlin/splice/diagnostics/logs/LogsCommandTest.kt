// NEW (JW-08): the `splice logs` verb — daemon-independent (pure LogFileSource read), provider
// filtering, tail bounding, missing-file tolerance. Every remediation path ends at daemon.log;
// before this there was no CLI verb to reach it.
package splice.diagnostics.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LogsCommandTest {

    // println writers, so `capture` still reads the verb off System.out.
    private val stdout = TerminalOutput(::println)
    private val stderr = TerminalOutput(System.err::println)

    private fun capture(env: Map<String, String?>, args: List<String>): Pair<Boolean, String> {
        val buf = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(buf, true))
        return try {
            LogsCommand(stdout, stderr).logs(args) { env[it] } to buf.toString()
        } finally {
            System.setOut(original)
        }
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
        val (ok, _) = capture(stateEnv(tmp), listOf("--bogus"))
        assertTrue(!ok)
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
// one poll (exactly the error-storm lines being watched). Drives the extracted followPoll step.
class LogsFollowDeltaTest {

    // println writers, so `pollCapture` still reads the verb off System.out.
    private val stdout = TerminalOutput(::println)
    private val stderr = TerminalOutput(System.err::println)

    private fun pollCapture(block: () -> Long): Pair<Long, String> {
        val buf = java.io.ByteArrayOutputStream()
        val original = System.out
        System.setOut(java.io.PrintStream(buf, true))
        return try {
            block() to buf.toString()
        } finally {
            System.setOut(original)
        }
    }

    private fun warned() = java.util.concurrent.atomic.AtomicBoolean(false)

    @org.junit.jupiter.api.Test
    fun `a follow poll prints each new line exactly once`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "old 1\nold 2\nold 3\n")
        val baseline = Files.size(log)
        Files.writeString(log, "new 1\nnew 2\n", java.nio.file.StandardOpenOption.APPEND)
        val (next, out) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), baseline, warned())
        }
        assertEquals(listOf("new 1", "new 2"), out.trim().lines(), "already-shown lines must not repeat")
        assertEquals(Files.size(log), next)
    }

    @org.junit.jupiter.api.Test
    fun `a 25-line burst inside one poll surfaces all 25 lines`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "seed\n")
        val baseline = Files.size(log)
        val burst = (1..25).joinToString("") { "storm $it\n" }
        Files.writeString(log, burst, java.nio.file.StandardOpenOption.APPEND)
        val (_, out) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), baseline, warned())
        }
        assertEquals((1..25).map { "storm $it" }, out.trim().lines(), "no line of the burst may drop")
        // A log that is empty when the follow starts is a start like any other.
        following(tmp.resolve("empty"), "") { empty, lines ->
            Files.writeString(empty, burst, java.nio.file.StandardOpenOption.APPEND)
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
        val command = LogsCommand(TerminalOutput { printed.lines.addAll(it.lines()) }, stderr)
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
        val baseline = Files.size(log)
        Files.writeString(log, "torn-half", java.nio.file.StandardOpenOption.APPEND)
        val cmd = LogsCommand(stdout, stderr)
        val (afterTorn, tornOut) = pollCapture {
            cmd.followPoll(log, LogFileSource(log), baseline, warned())
        }
        assertEquals("", tornOut.trim(), "an incomplete line must not print")
        assertEquals(baseline, afterTorn, "the baseline must not advance past unprinted bytes")
        Files.writeString(log, "-done\n", java.nio.file.StandardOpenOption.APPEND)
        val (_, doneOut) = pollCapture {
            cmd.followPoll(log, LogFileSource(log), afterTorn, warned())
        }
        assertEquals(listOf("torn-half-done"), doneOut.trim().lines())
        // New lines the follow may not read are said once, and arrive when it may.
        following(tmp.resolve("denied"), "shown\n") { denied, lines ->
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("-w-------"))
            Files.writeString(denied, "hidden\n", java.nio.file.StandardOpenOption.APPEND)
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
        val baseline = Files.size(log)
        Files.writeString(
            log,
            "[claudex] mine\n[claude-grok] theirs\n[claudex] mine too\n",
            java.nio.file.StandardOpenOption.APPEND,
        )
        val (next, out) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log, "[claudex]"), baseline, warned())
        }
        assertEquals(listOf("[claudex] mine", "[claudex] mine too"), out.trim().lines())
        assertEquals(Files.size(log), next, "filtered-out bytes still advance the baseline")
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
        val bigBaseline = Files.size(log)
        Files.writeString(log, "gen2 a\ngen2 b\ngen2 c-par") // roll, writer caught mid-line
        val (next, out) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), bigBaseline, warned())
        }
        assertEquals(
            listOf("gen2 a", "gen2 b"),
            out.trim().lines(),
            "the torn line is withheld, as DR-100 requires",
        )
        assertEquals(
            14L,
            next,
            "the baseline is the end of the last PRINTED line, not the ${Files.size(log)}-byte stat",
        )

        Files.writeString(log, "tial\n", java.nio.file.StandardOpenOption.APPEND)
        val (_, completed) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), next, warned())
        }
        assertEquals(
            listOf("gen2 c-partial"),
            completed.trim().lines(),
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
        val baseline = Files.size(log)
        val giant = "x".repeat(LOG_TAIL_BYTES + 10) // one line, longer than the whole read window
        Files.writeString(log, giant + "\nafter the giant\n", java.nio.file.StandardOpenOption.APPEND)

        val (next, out) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), baseline, warned())
        }
        assertTrue(next > baseline, "the poll must advance past an over-long line instead of freezing")
        assertTrue(out.contains("exceeds"), "the skip is announced in-band rather than leaving a silent gap: $out")

        val (after, rest) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), next, warned())
        }
        // Exact, not `contains`: the first fix consumed only the window, so the next poll started
        // MID-LINE and emitted the giant's remaining bytes as a fake standalone line before this
        // one. The over-long line must be skipped WHOLE — no fragment may leak.
        assertEquals(
            listOf("after the giant"),
            rest.trim().lines(),
            "only the following line may appear — no tail fragment of the skipped one: $rest",
        )
        assertEquals(Files.size(log), after, "and the follow is caught up, not stuck")
    }

    // DR-135 (review 2026-08-31): the --follow START, the shape the row actually names. The first
    // fix repaired only followPoll's discontinuity branch, while logs() printed tail() and
    // followTail independently stat'd Files.size — the same stat-versus-read split one level up,
    // reached on every --follow start against a torn tail rather than only on a roll.
    @org.junit.jupiter.api.Test
    fun `the follow start baselines from what it printed, not a size stat`(@TempDir tmp: Path) {
        val log = tmp.resolve("daemon.log")
        Files.writeString(log, "shown\ntorn-head") // writer caught mid-line, codex's repro shape
        val (baseline, shown) = pollCapture {
            LogsCommand(stdout, stderr).followStart(LogFileSource(log), 50)
        }
        assertEquals(listOf("shown"), shown.trim().lines(), "the torn line is withheld at the start too")
        assertEquals(6L, baseline, "the start baseline is the end of 'shown\\n', not the ${Files.size(log)}-byte stat")

        Files.writeString(log, "-done\n", java.nio.file.StandardOpenOption.APPEND)
        val (_, completed) = pollCapture {
            LogsCommand(stdout, stderr).followPoll(log, LogFileSource(log), baseline, warned())
        }
        assertEquals(
            listOf("torn-head-done"),
            completed.trim().lines(),
            "the finished line arrives WHOLE — pre-fix the start baseline had eaten its head and " +
                "printed a bare '-done'",
        )
    }
}
