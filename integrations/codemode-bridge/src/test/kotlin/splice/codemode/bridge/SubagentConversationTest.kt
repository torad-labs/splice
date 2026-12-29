// Two Claude Code subagents of one session often open with identical words: the same CLAUDE.md context comes first in
// each. They are two conversations all the same, the way codex keeps one thread per conversation, so neither waits on
// the other's turn, and neither is ever served the other's script.
package splice.codemode.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.CodeModeWireItems.body
import splice.codemode.bridge.CodeModeWireItems.output
import splice.codemode.bridge.CodeModeWireItems.read
import splice.codemode.bridge.CodeModeWireItems.user
import splice.codemode.bridge.state.CodeModeTurnIdentity
import splice.core.turn.TurnOutcome
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep

private const val OPENING = """{"role":"developer","content":"s"}"""

class SubagentConversationTest : CodeModeBridgeTestSupport() {

    @Test
    fun `two subagents that open with the same words run their turns at once`() = runTest {
        val manager = bridge(QueuedRuntime(ArrayDeque(listOf(script(), script()))))
        val opening = body(listOf(OPENING, user("start")))
        val firstPosted = CompletableDeferred<Unit>()
        val firstAnswered = CompletableDeferred<Unit>()
        val first = async {
            manager.interceptor(ofAgent(turn(), "agent-a"), outer(), disableParallel = false)
                .intercept(opening, RecordingSink()) {
                    firstPosted.complete(Unit)
                    firstAnswered.await()
                    RoundResult.Outcome(outerOutcome())
                }
        }
        firstPosted.await()
        val secondPosted = CompletableDeferred<Unit>()
        val second = async {
            manager.interceptor(ofAgent(turn(), "agent-b"), outer(), disableParallel = false)
                .intercept(opening, RecordingSink()) {
                    secondPosted.complete(Unit)
                    RoundResult.Outcome(outerOutcome())
                }
        }
        testScheduler.advanceUntilIdle()
        val ranAtOnce = secondPosted.isCompleted
        firstAnswered.complete(Unit)
        first.await()
        second.await()
        assertTrue(ranAtOnce, "the second subagent's turn went upstream while the first one's was still answering")
    }

    @Test
    fun `a subagent is never served another subagent's script, and each resumes its own`() = runTest {
        val runtime = QueuedRuntime(ArrayDeque(listOf(script(), script())))
        val manager = bridge(runtime)
        val opening = body(listOf(OPENING, user("start")))
        val firstSink = RecordingSink()
        manager.interceptor(ofAgent(turn(), "agent-a"), outer(), disableParallel = false)
            .intercept(opening, firstSink) { RoundResult.Outcome(outerOutcome()) }
        val firstId = firstSink.tools.single().id

        val secondSink = RecordingSink()
        var secondPosted = false
        manager.interceptor(ofAgent(turn(), "agent-b"), outer(), disableParallel = false)
            .intercept(opening, secondSink) {
                secondPosted = true
                RoundResult.Outcome(outerOutcome())
            }
        val secondId = secondSink.tools.single().id
        assertTrue(secondPosted, "the second subagent's request went upstream instead of replaying the first's step")
        assertNotEquals(firstId, secondId, "each subagent got a callback of its own script")

        val first = resume(manager, "agent-a", firstId, "A")
        assertTrue(first is TurnOutcome.Success && !first.hasToolUse, first.toString())
        assertEquals(listOf("A"), received(runtime.cells[0]), "the first script got its own result")
        assertEquals(1, runtime.cells[1].advances, "the second subagent's script stayed parked")

        val second = resume(manager, "agent-b", secondId, "B")
        assertTrue(second is TurnOutcome.Success && !second.hasToolUse, second.toString())
        assertEquals(listOf("B"), received(runtime.cells[1]), "the second script got its own result")
        assertEquals(listOf(2, 2), runtime.cells.map { it.advances }, "each script advanced on its own callback alone")
        assertTrue(logLines.none { "abandoned record" in it }, logLines.joinToString("\n"))
    }

    /** [agentId] sends back [result] for its script's Read call [id]. */
    private suspend fun resume(manager: CodexCodeModeBridge, agentId: String, id: String, result: String): TurnOutcome =
        manager.interceptor(ofAgent(turn(id, result), agentId), disableParallel = false)
            .intercept(body(listOf(OPENING, user("start"), read(id), output(id, result))), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }.turn()

    /** The result texts [cell] was given, in order. */
    private fun received(cell: ScriptedCell): List<String> = cell.results.flatten().map { it.output }

    /** [turn] as the head builds it for a request headed with [agentId]. */
    private fun ofAgent(turn: CodexCodeModeBridge.Turn, agentId: String) =
        turn.copy(conversationKey = CodeModeTurnIdentity().conversationKey(turn.conversationKey, agentId))

    private fun script() = ArrayDeque<CodeModeStep>(
        listOf(
            CodeModeStep.Calls(listOf(call("runtime-1", "Read"))),
            CodeModeStep.Completed("done"),
        ),
    )
}
