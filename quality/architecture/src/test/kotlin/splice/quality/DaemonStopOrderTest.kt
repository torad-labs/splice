// NEW (V4-97): the daemon's TEARDOWN ORDER, pinned at the call sites that write it.
//
// WHAT THE SIBLING TESTS DO NOT COVER. DaemonStopBudgetTest pins the stop ladder's NUMBERS — each
// budget inside the next — and HeadServerStopDrainTest proves one head drains a held turn instead
// of tearing its socket. Neither says anything about the ORDER of the phases around that drain:
//
//   (a) Daemon.stop() cancels the provider probe scope only AFTER the head drain: a token refresh a live
//       turn started during the drain runs in that scope, and would be cancelled under the turn.
//   (b) A head's stop goes from HeadServer to HeadLifecycle to TurnService.settle, which drains in-flight
//       turns, detached compactions included, BEFORE driver.stopDetached() ends what still runs.
//   (c) DaemonRun's teardown uses the Boolean of AsyncFileIo.drain() and drains before it releases the
//       daemon lock: false means log and usage writes were lost, and this is the last place to say so.
//   (d) TurnStreamer guards nothing on `detachedScope.isActive` while nothing cancels that scope.
//
// WHY THIS WALL READS THE SOURCE: the collaborators in (a) are private fields Daemon builds inline, those
// in (b) and (d) are internal to their module, and (c) is a return value with no state to observe.
//
// Every anchor has to be present exactly once: an absent or repeated one fails by name, it does not skip.
package splice.quality

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

private const val DAEMON_REL = "app/src/main/kotlin/splice/app/Daemon.kt"
private const val HEAD_SERVER_REL = "features/turns/src/main/kotlin/splice/head/HeadServer.kt"
private const val HEAD_LIFECYCLE_REL = "features/turns/src/main/kotlin/splice/head/HeadLifecycle.kt"

// The drain itself, since Nov 2026: one for a head's own stop and for a gateway's provider runtime.
private const val TURN_SERVICE_REL = "features/turns/src/main/kotlin/splice/head/TurnService.kt"
private const val DAEMON_RUN_REL = "app/src/main/kotlin/splice/app/DaemonRun.kt"
private const val TURN_STREAMER_REL = "features/turns/src/main/kotlin/splice/head/turn/TurnStreamer.kt"

class DaemonStopOrderTest {

    private val map = ProjectMap.fromSystemProperties()

    /** One production file with its COMMENTS AND STRINGS BLANKED. A law about what the code does must not
     *  be satisfiable — or broken — by words: every anchor below names a call, and a KDoc line or a message
     *  that mentions the call by name would otherwise count as the call itself. */
    private fun code(rel: String): String {
        val file = File(map.root, rel)
        assertTrue(file.exists(), "$rel is missing — this wall's subject is absent, which cannot pass")
        return KotlinText.blankCommentsAndStrings(declaredRead(file).readText())
    }

    @Test
    fun `Daemon stop cancels the provider probe scope AFTER the heads have drained`() {
        val source = code(DAEMON_REL)
        val drain = requireOnce(source, "headShutdown.stopHeads(", DAEMON_REL)
        val cancelProbes = requireOnce(source, "controlPlane.cancelProbes()", DAEMON_REL)
        assertTrue(
            drain < cancelProbes,
            "$DAEMON_REL: controlPlane.cancelProbes() runs at offset $cancelProbes, BEFORE the head " +
                "drain at $drain. The probe scope is the scope ProviderAssembly hands every provider, " +
                "so cancelling it first means a SingleFlight token refresh raised by a turn still " +
                "streaming inside the 45s drain is cancelled by a job that turn does not own — a " +
                "foreign CancellationException in a live turn. Cancel the probes AFTER stopHeads returns.",
        )
    }

    @Test
    fun `HeadServer stop drains detached compactions within the budget and ends only what is still running`() {
        val head = code(HEAD_SERVER_REL)
        requireOnce(head, "private val lifecycle = HeadLifecycle(", HEAD_SERVER_REL)
        requireOnce(head, "override suspend fun stop(): Unit = lifecycle.stop()", HEAD_SERVER_REL)
        // The lifecycle hands the drain to the turn service, which a gateway's provider runtime drains through too.
        requireOnce(code(HEAD_LIFECYCLE_REL), "turns.settle(engine)", HEAD_LIFECYCLE_REL)
        val source = code(TURN_SERVICE_REL)
        val drainLoop = requireOnce(source, "while (inflight > 0", TURN_SERVICE_REL)
        val stopDetached = requireOnce(source, "driver.stopDetached()", TURN_SERVICE_REL)
        assertTrue(
            drainLoop < stopDetached,
            "$TURN_SERVICE_REL: driver.stopDetached() runs at offset $stopDetached, BEFORE the in-flight " +
                "drain loop at $drainLoop. A detached compaction OUTLIVES its client: its handed-off " +
                "slot travels with the drive and the drain budget belongs to that feature — a detached " +
                "compaction that finishes inside the budget releases its slot and keeps its recording " +
                "for the retry. Ending detached compactions first makes the client's retry start a " +
                "SECOND upstream turn. Drain first; stopDetached ends only what is STILL running once " +
                "the budget is spent.",
        )
    }

    @Test
    fun `the teardown does not discard whether the file lane actually flushed`() {
        val source = code(DAEMON_RUN_REL)
        val statement = requireOnce(source, "AsyncFileIo.drain()", DAEMON_RUN_REL)
        assertFalse(
            discards(source, statement, "AsyncFileIo.drain()"),
            "$DAEMON_RUN_REL: AsyncFileIo.drain()'s Boolean is DISCARDED — the call stands alone as a " +
                "statement. A false means the file lane did not flush inside its timeout, so " +
                "daemon.log, usage and economics writes were lost on the way out, and this is the last " +
                "point before lock.close() and the halt watchdog where that loss is still reportable. " +
                "Consume it: log the failure, do not drop it.",
        )
        val lockClose = requireOnce(source, "lock.close()", DAEMON_RUN_REL)
        assertTrue(
            statement < lockClose,
            "$DAEMON_RUN_REL: the file-lane drain must precede lock.close(), or the lock is released while " +
                "writes are still queued and a restarting daemon races them",
        )
    }

    @Test
    fun `TurnStreamer's detached-scope guard is either live or gone, never dead`() {
        val source = code(TURN_STREAMER_REL)
        val cancelsScope = source.contains("detachedScope.cancel()") ||
            source.contains("detachedScope.coroutineContext.cancel()")
        if (cancelsScope) return // the guard is live: something really does cancel the scope.
        assertFalse(
            source.contains("detachedScope.isActive"),
            "$TURN_STREAMER_REL: `detachedScope.isActive` guards the FrameRecording, but nothing cancels that " +
                "scope — stopDetached() calls cancelChildren(), which leaves the scope active, so the guard " +
                "can never be false and the branch behind it is dead.",
        )
    }

    /** THE READER'S OWN RED-GREEN PROOF. Both predicates above reduce to "anchor A precedes anchor
     *  B in the comment-stripped source" and "a required anchor is present". A reader that stopped
     *  matching would report green forever, so the same two predicates are applied here to synthetic
     *  sources whose verdict is known — including the boring case, a source with nothing in it. */
    @Test
    fun `the order predicate itself fails on a synthetic violation and passes on its compliant twin`() {
        val compliant = "fun stop() {\n    headShutdown.stopHeads(a)\n    controlPlane.cancelProbes()\n}"
        val violating = "fun stop() {\n    controlPlane.cancelProbes()\n    headShutdown.stopHeads(a)\n}"
        assertTrue(
            precedes(compliant, "headShutdown.stopHeads(", "controlPlane.cancelProbes()"),
            "the predicate must hold on the compliant twin, or every green above is meaningless",
        )
        assertFalse(
            precedes(violating, "headShutdown.stopHeads(", "controlPlane.cancelProbes()"),
            "the predicate must FAIL on the synthetic violation — a wall that cannot fail is not a wall",
        )
        // The BORING case: an empty source, where a reader that treats "not found" as "in order"
        // passes vacuously. requireOnce must refuse it instead.
        assertFalse(
            runCatching { requireOnce("", "headShutdown.stopHeads(", "synthetic") }.isSuccess,
            "an absent anchor must FAIL by name, never count as satisfied — an empty source is the " +
                "case a source reader gets waved through on",
        )
        assertFalse(
            runCatching { requireOnce("a()\na()\n", "a()", "synthetic") }.isSuccess,
            "an anchor matching twice must FAIL: 'the first occurrence' is not an order law, and a " +
                "duplicated call site means the wall is pinning the wrong one",
        )
        // Words must not satisfy an anchor, or the fix could be a rewritten KDoc or a log line.
        for (words in listOf("// a()\n", "/* a() */\n", "log(\"a()\")\n")) {
            assertFalse(
                runCatching { requireOnce(KotlinText.blankCommentsAndStrings(words), "a()", "synthetic") }.isSuccess,
                "an anchor named only in words must not count as the call: $words",
            )
        }
        for (dropped in listOf("a()\nb()", "a(); b()", "run { a() }", "val _ = a()\nb()")) {
            assertTrue(discards(dropped, dropped.indexOf("a()"), "a()"), "the result is dropped: $dropped")
        }
        for (used in listOf("if (!a()) b()", "val ok = a()\nb()", "val ok =\n    a()\nb()", "a()\n    .also(::b)")) {
            assertFalse(discards(used, used.indexOf("a()"), "a()"), "the result is used: $used")
        }
    }

    /** Whether the result of [call], written at [at] in [source], is dropped: the call is a whole statement, or is
     *  given to `val _`. A line that ends in an operator, an opening parenthesis or a comma goes on to the call. */
    private fun discards(source: String, at: Int, call: String): Boolean {
        val before = source.substring(0, at)
        val statement = before.substring(before.indexOfLast { it in "\n;{}" } + 1).trim()
        val goesOn = statement.isEmpty() && before.trimEnd().lastOrNull()?.let { it in "=(,&|!?:+." } == true
        val named = statement.isNotEmpty() && !Regex("val\\s+_\\s*=").matches(statement)
        val after = source.substring(at + call.length)
        val ends = Regex("[ \\t]*(?:[;}]|\\n(?!\\s*\\??\\.)|$)").matchesAt(after, 0)
        return !goesOn && !named && ends
    }
}

/** The offset of [anchor] in [source], asserting it appears EXACTLY once. Absence and duplication
 *  both fail by name: an order law over an anchor that is missing, or over one of several identical
 *  call sites, is not a law. */
private fun requireOnce(source: String, anchor: String, where: String): Int {
    val first = source.indexOf(anchor)
    check(first >= 0) {
        "$where: anchor `$anchor` not found — this wall's subject moved or was renamed, so its " +
            "silence means nothing. Re-point the anchor rather than deleting the law."
    }
    val second = source.indexOf(anchor, first + 1)
    check(second < 0) {
        "$where: anchor `$anchor` appears more than once (offsets $first and $second) — an order " +
            "assertion over one of several identical call sites pins whichever happens to be first"
    }
    return first
}

private fun precedes(source: String, first: String, second: String): Boolean =
    requireOnce(source, first, "predicate-proof") < requireOnce(source, second, "predicate-proof")
