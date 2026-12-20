// NEW: #525 (2026-11-12): a ChatGPT head that runs code mode finishes the answer it is giving at a restart, beside the
// next daemon, and the conversation's next request, which the next daemon answers, carries what that answer recorded.
// 2026-11-13: a conversation at rest at the restart is one the next daemon takes from the retiring one's list, its
// journal unread until that conversation's next request, which carries the script all the same.
package splice.codemode.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.state.handover.CodeModeHoldFiles
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep
import java.nio.file.Files
import java.nio.file.Path

internal class CodeModeRetireHandOverTest : CodeModeBridgeTestSupport() {
    @Test
    fun `a script turn the retiring daemon finishes beside the next one is in that conversation's next request`() =
        runTest {
            val runtime = ScriptedRuntime(
                ArrayDeque(listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))),
            )
            val retiring = bridge(runtime)
            val answering = CompletableDeferred<Unit>()
            val upstreamAnswers = CompletableDeferred<Unit>()
            val first = RecordingSink()
            val kept = async {
                retiring.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, first) {
                    answering.complete(Unit)
                    upstreamAnswers.await()
                    RoundResult.Outcome(outerOutcome())
                }
            }
            answering.await()
            retiring.onHeadRetire()
            // The hand-over ends the daemon's probe scope right after the heads retire, which is the provider's stop.
            retiring.onProviderStop()
            // The next daemon starts while the retiring one is still answering that turn.
            val next = bridge(QueuedRuntime(ArrayDeque()))
            upstreamAnswers.complete(Unit)
            kept.await()
            val id = first.tools.single().id

            var sent = ""
            next.interceptor(turn(id, "X"), disableParallel = false)
                .intercept(requestWithResult(id, "X"), RecordingSink()) {
                    sent = it
                    RoundResult.Outcome(completedOutcome())
                }
            assertTrue("outer-call" in sent, "the script the retiring daemon ran is in the next request: $sent")
            assertTrue("source was not rerun" in sent, "the script parked at the hand-over is told once as lost: $sent")
            next.onHeadStop()
            retiring.onHeadStop()
        }

    @Test
    fun `a script finished before the restart is in that conversation's next request to the next daemon`() = runTest {
        val steps = listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))
        // The default retention, as a head runs: conversations may wait on the disk alone.
        val retiring = bridge(ScriptedRuntime(ArrayDeque(steps)), retention = CodeModeRetention())
        val first = RecordingSink()
        retiring.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, first) { RoundResult.Outcome(outerOutcome()) }
        val id = first.tools.single().id
        retiring.interceptor(turn(id, "X"), disableParallel = false)
            .intercept(requestWithResult(id, "X"), RecordingSink()) { RoundResult.Outcome(completedOutcome()) }
        retiring.onHeadRetire()
        retiring.onProviderStop()

        val next = bridge(QueuedRuntime(ArrayDeque()), retention = CodeModeRetention())
        var sent = ""
        val asked = requestWithResult(id, "X").removeSuffix("]}") + """,{"role":"user","content":"Next."}]}"""
        next.interceptor(turn(), disableParallel = false).intercept(asked, RecordingSink()) {
            sent = it
            RoundResult.Outcome(completedOutcome())
        }
        assertTrue("outer-call" in sent, "the script the retiring daemon ran is in the next request: $sent")
        assertFalse(id in sent, "the call that script made of the client stays out of it: $sent")
        next.onHeadStop()
    }

    @Test
    fun `a script the restart stopped is told to that conversation's next request to the next daemon`() = runTest {
        // The script asked its client for a read and waits for the answer when the daemon retires. No turn of the
        // conversation is answering, so the retiring daemon lets it go, and the script is lost with its process.
        val steps = listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))
        val retiring = bridge(ScriptedRuntime(ArrayDeque(steps)), retention = CodeModeRetention())
        val first = RecordingSink()
        retiring.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, first) { RoundResult.Outcome(outerOutcome()) }
        val id = first.tools.single().id
        retiring.onHeadRetire()
        retiring.onProviderStop()

        val next = bridge(QueuedRuntime(ArrayDeque()), retention = CodeModeRetention())
        assertTrue(logLines.any { "1 conversation(s) taken from the retiring daemon's list" in it }, "$logLines")
        var sent = ""
        next.interceptor(turn(id, "X"), disableParallel = false)
            .intercept(requestWithResult(id, "X"), RecordingSink()) {
                sent = it
                RoundResult.Outcome(completedOutcome())
            }
        assertTrue("source was not rerun" in sent, "the model is told its script stopped and was not rerun: $sent")
        next.onHeadStop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `next daemon waits on active hold while serving idle conversations immediately`() = runTest {
        val convA = turn().copy(conversationKey = "conv-held")
        val convB = turn().copy(conversationKey = "conv-idle")
        val retiring = bridge(
            QueuedRuntime(ArrayDeque(listOf(twoStep(), ArrayDeque(listOf(CodeModeStep.Completed("held-done")))))),
            retention = CodeModeRetention(),
        )
        val idleId = finishScript(retiring, convB, "outer-idle", "B")
        val answering = CompletableDeferred<Unit>()
        val upstreamAnswers = CompletableDeferred<Unit>()
        val heldReplies = ArrayDeque(listOf(outerOutcome("outer-held"), completedOutcome()))
        val kept = async {
            retiring.interceptor(convA, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
                if (heldReplies.size == 2) {
                    answering.complete(Unit)
                    upstreamAnswers.await()
                }
                RoundResult.Outcome(heldReplies.removeFirst())
            }
        }
        answering.await()
        retiring.onHeadRetire()
        retiring.onProviderStop()

        val next = bridge(QueuedRuntime(ArrayDeque()), retention = CodeModeRetention())
        assertTrue(logLines.any { "1 conversation(s) still held by the retiring daemon" in it }, "$logLines")
        val heldJournal = retiring.registry.files.path(keyOf(convA)).toAbsolutePath().normalize()
        val idleSent = followUp(next, convB, idleId, "B")
        assertTrue("outer-idle" in idleSent, "idle conversation ran on next while conv-held was still active")
        next.keptStore().clear()
        assertHeldAfterClear(next, heldJournal)

        var adoptedSent = ""
        val nextRequest = """{"input":[{"role":"developer","content":"s"},{"role":"user","content":"After held."}]}"""
        val nextOnHeld = async {
            next.interceptor(convA, disableParallel = false).intercept(nextRequest, RecordingSink()) {
                adoptedSent = it
                RoundResult.Outcome(completedOutcome())
            }
        }
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(nextOnHeld.isCompleted, "next must wait until retiring releases the active hold")

        upstreamAnswers.complete(Unit)
        kept.await()
        advanceTimeBy(1_000L)
        nextOnHeld.await()
        assertTrue("outer-held" in adoptedSent, "next adopted the released conversation's script: $adoptedSent")
        next.onHeadStop()
        retiring.onHeadStop()
    }

    @Test
    fun `stale-generation stop cannot overwrite journals updated by the next daemon`() = runTest {
        val convA = turn().copy(conversationKey = "conv-fence-a")
        val convB = turn().copy(conversationKey = "conv-fence-b")
        val retiring = bridge(
            QueuedRuntime(ArrayDeque(listOf(twoStep(), ArrayDeque(listOf(CodeModeStep.Completed("old-a-done")))))),
            retention = CodeModeRetention(),
        )
        finishScript(retiring, convB, "outer-old-b", "B")

        val answering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val keptReplies = ArrayDeque(listOf(outerOutcome("outer-old-a"), completedOutcome()))
        val kept = async {
            retiring.interceptor(convA, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
                if (keptReplies.size == 2) {
                    answering.complete(Unit)
                    release.await()
                }
                RoundResult.Outcome(keptReplies.removeFirst())
            }
        }
        answering.await()
        retiring.onHeadRetire()
        retiring.onProviderStop()

        val next = bridge(QueuedRuntime(ArrayDeque(listOf(twoStep(), twoStep()))), retention = CodeModeRetention())
        val nextBRequest = """{"input":[{"role":"developer","content":"s"},{"role":"user","content":"Next B."}]}"""
        val nextBId = finishScript(next, convB, "outer-next-b", "NB", nextBRequest)
        release.complete(Unit)
        kept.await()
        val nextARequest = """{"input":[{"role":"developer","content":"s"},{"role":"user","content":"Next A."}]}"""
        val nextAId = finishScript(next, convA, "outer-next-a", "NA", nextARequest)

        // Retiring finishes its final head stop AFTER next already wrote new turns to both conversations.
        retiring.onHeadStop()
        next.onHeadStop()

        val reopened = bridge(QueuedRuntime(ArrayDeque()), retention = CodeModeRetention())
        val sentB = followUp(reopened, convB, nextBId, "NB", nextBRequest)
        val sentA = followUp(reopened, convA, nextAId, "NA", nextARequest)
        assertTrue("outer-next-b" in sentB, "retiring stop overwrote let-go conversation B: $sentB")
        assertTrue("outer-next-a" in sentA, "retiring stop overwrote released conversation A: $sentA")
        reopened.onHeadStop()
    }

    @Test
    fun `retired head rejects late turns for let-go conversations without altering disk`() = runTest {
        val convA = turn().copy(conversationKey = "conv-active")
        val convB = turn().copy(conversationKey = "conv-letgo")
        val retiring = bridge(QueuedRuntime(ArrayDeque(listOf(twoStep(), twoStep()))), retention = CodeModeRetention())
        retiring.interceptor(convB, disableParallel = false)
            .intercept(BASE_REQUEST, RecordingSink()) { RoundResult.Outcome(outerOutcome("outer-b")) }
        val answering = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val kept = async {
            retiring.interceptor(convA, disableParallel = false).intercept(BASE_REQUEST, RecordingSink()) {
                answering.complete(Unit)
                release.await()
                RoundResult.Outcome(outerOutcome("outer-a"))
            }
        }
        answering.await()
        retiring.onHeadRetire()
        val fileB = retiring.registry.files.path(keyOf(convB))
        val before = Files.readAllBytes(fileB)

        var cancelled: CancellationException? = null
        try {
            retiring.interceptor(convB, disableParallel = false)
                .intercept(BASE_REQUEST, RecordingSink()) { error("retired head must not post let-go conversation") }
        } catch (error: CancellationException) {
            cancelled = error
        }
        assertTrue(cancelled != null && "retired" in cancelled.message.orEmpty(), cancelled?.message ?: "missing")
        assertArrayEquals(before, Files.readAllBytes(fileB))

        release.complete(Unit)
        kept.await()
        retiring.onHeadStop()
    }

    @Test
    fun `stale hold file from a crashed retiring daemon is removed at boot and conversation loads`() = runTest {
        val retiring = bridge(ScriptedRuntime(twoStep()), retention = CodeModeRetention())
        val first = RecordingSink()
        retiring.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, first) { RoundResult.Outcome(outerOutcome("outer-stale")) }
        val id = first.tools.single().id
        retiring.onHeadStop()

        val journal = retiring.registry.files.path(keyOf(turn()))
        val staleHold = CodeModeHoldFiles.beside(journal)
        Files.writeString(staleHold, "")
        assertTrue(Files.exists(staleHold))

        val next = bridge(QueuedRuntime(ArrayDeque()), retention = CodeModeRetention())
        assertFalse(Files.exists(staleHold), "unlocked stale hold file must be removed at boot")
        var sent = ""
        next.interceptor(turn(id, "X"), disableParallel = false)
            .intercept(requestWithResult(id, "X"), RecordingSink()) {
                sent = it
                RoundResult.Outcome(completedOutcome())
            }
        assertTrue("outer-stale" in sent && "source was not rerun" in sent, sent)
        next.onHeadStop()
    }

    private suspend fun finishScript(
        manager: CodexCodeModeBridge,
        base: CodexCodeModeBridge.Turn,
        callId: String,
        output: String,
        request: String = BASE_REQUEST,
    ): String {
        val sink = RecordingSink()
        manager.interceptor(base, disableParallel = false)
            .intercept(request, sink) { RoundResult.Outcome(outerOutcome(callId)) }
        val id = sink.tools.single().id
        val withResult = withToolResult(request, id, output)
        manager.interceptor(base.copy(toolResults = listOf(result(id, output))), disableParallel = false)
            .intercept(withResult, RecordingSink()) { RoundResult.Outcome(completedOutcome()) }
        return id
    }

    private suspend fun followUp(
        manager: CodexCodeModeBridge,
        base: CodexCodeModeBridge.Turn,
        id: String,
        output: String,
        request: String = BASE_REQUEST,
    ): String {
        var sent = ""
        val asked = withToolResult(request, id, output).removeSuffix("]}") +
            """,{"role":"user","content":"After."}]}"""
        manager.interceptor(base, disableParallel = false).intercept(asked, RecordingSink()) {
            sent = it
            RoundResult.Outcome(completedOutcome())
        }
        return sent
    }

    private fun withToolResult(request: String, id: String, output: String): String =
        request.removeSuffix("]}") +
            """,{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"$id","output":"$output"}]}"""

    private fun twoStep(): ArrayDeque<CodeModeStep> = ArrayDeque(
        listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done")),
    )

    private fun result(id: String, output: String) = splice.upstream.codemode.CodeModeResult(id, output)

    private fun assertHeldAfterClear(next: CodexCodeModeBridge, heldJournal: Path) {
        assertTrue(next.registry.files.held.holds(heldJournal), "next daemon forgot the held conversation $heldJournal")
        assertTrue(
            Files.exists(CodeModeHoldFiles.beside(heldJournal)),
            "clear removed the hold marker ${CodeModeHoldFiles.beside(heldJournal)}",
        )
    }

    private fun keyOf(turn: CodexCodeModeBridge.Turn): String =
        splice.codemode.bridge.state.CodeModeTurnIdentity().turnKey(turn)
}
