// What a chat stream's ending tells the client: a finish_reason the dialect does not know fails the turn instead of
// grading the cut-off text a clean stop; a finished empty answer is the model's closed message; a stream torn
// mid-arguments is a tear, not the backend's corrupt JSON; a finished stream with its bill is read no further; a new
// call reusing an open index is its own tool_use.
package splice.dialect.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.Tear
import splice.core.turn.TurnOutcome
import splice.upstream.retry.WatchdogFired

private const val TOOL_HALF = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"t1",
    "function":{"name":"Write","arguments":"{\"path\":\"a"}}]}}]}"""
private const val TOOL_REST = """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"}"}}]}}]}"""

private fun finish(reason: String) = """{"choices":[{"delta":{},"finish_reason":"$reason"}]}"""

class ChatHonestEndingTest {

    @Test
    fun `reader cancellation escapes unless the watchdog ended the round`() = runTest {
        val cancelled = CancellationException("reader cancelled")
        val events = flow {
            emit(ev("""{"choices":[{"delta":{"content":"partial"}}],"usage":{"completion_tokens":7}}"""))
            throw cancelled
        }
        val thrown = try {
            ChatStreamTranslator(ctx()).driveTurn(events, Rec())
            null
        } catch (error: CancellationException) {
            error
        }
        assertSame(cancelled, thrown)

        val idle = WatchdogFired.Idle(idleMs = 20_000, sawClientFrame = true, limitMs = 20_000)
        val stalled = ChatStreamTranslator(firedCtx(idle)).driveTurn(events, Rec()) as TurnOutcome.Failure
        assertEquals(idle.cause, stalled.cause)
        assertEquals("partial", stalled.partial?.text?.bodyText)
        assertEquals(7L, stalled.partial?.usage?.outputTokens)

        val cap = WatchdogFired.TotalCap(90_000)
        val expired = ChatStreamTranslator(firedCtx(cap)).driveTurn(events, Rec()) as TurnOutcome.Failure
        assertEquals(cap.cause, expired.cause)
        assertEquals(null, expired.partial)
    }

    @Test
    fun `only a runtime failure after output can be returned with salvage`() = runTest {
        val fault = IllegalStateException("reader fault")
        val thrown = try {
            ChatStreamTranslator(ctx()).driveTurn(flow { throw fault }, Rec())
            null
        } catch (error: IllegalStateException) {
            error
        }
        assertSame(fault, thrown)

        val events = flow {
            emit(ev("""{"choices":[{"delta":{"content":"partial"}}]}"""))
            throw fault
        }
        val failed = ChatStreamTranslator(ctx()).driveTurn(events, Rec()) as TurnOutcome.Failure
        assertTrue(failed.cause is FailureCause.Splice.Internal)
        assertEquals("partial", failed.partial?.text?.bodyText)
        assertEquals("chat: upstream stream failed ($fault); retry", failed.evidence.message)
    }

    @Test
    fun `a finish_reason that names no finished answer fails the turn`() = runTest {
        val outcome = driveEvents(
            ev("""{"choices":[{"delta":{"content":"half an ans"}}]}"""),
            ev("""{"choices":[{"delta":{},"finish_reason":"insufficient_system_resource"}]}"""),
        )
        val failure = outcome as TurnOutcome.Failure
        assertTrue(failure.cause is FailureCause.Provider.Unrecognized, "${failure.cause}")
        assertTrue(failure.evidence.message.contains("insufficient_system_resource"), failure.evidence.message)
    }

    @Test
    fun `a finished empty answer is the model's closed message, a cut one is not`() = runTest {
        val stopped = driveEvents(ev("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""")) as TurnOutcome.Success
        assertTrue(stopped.shape.messageClosed)
        val cut = driveEvents(ev("""{"choices":[{"delta":{},"finish_reason":"length"}]}""")) as TurnOutcome.Success
        assertFalse(cut.shape.messageClosed)
    }

    @Test
    fun `a stream torn mid tool arguments is a tear with the tool open`() = runTest {
        val outcome = driveEvents(ev(TOOL_HALF))
        val failure = outcome as TurnOutcome.Failure
        assertEquals(FailureCause.Path.Torn(Tear.NO_TERMINAL, toolOpen = true), failure.cause)
        // What the gateway reads before it ends a cut turn at tool_use (ReanchorContinuation.toolCutSalvage).
        assertTrue(failure.partial!!.toolTearOpen, "the client holds half a call")
    }

    @Test
    fun `a stream stalled mid tool arguments leaves the tool open`() = runTest {
        val events = flow {
            emit(ev(TOOL_HALF))
            throw CancellationException("idle")
        }
        val idle = WatchdogFired.Idle(idleMs = 20_000, sawClientFrame = true, limitMs = 20_000)
        val stalled = ChatStreamTranslator(firedCtx(idle)).driveTurn(events, Rec()) as TurnOutcome.Failure
        assertTrue(stalled.partial!!.toolTearOpen)
    }

    @Test
    fun `a stream cut after the arguments completed leaves a call the client can run`() = runTest {
        val outcome = driveEvents(ev(TOOL_HALF), ev(TOOL_REST)) as TurnOutcome.Failure
        assertEquals(FailureCause.Path.Torn(Tear.NO_TERMINAL, toolOpen = false), outcome.cause)
        assertTrue(outcome.partial!!.hasToolUse)
        assertFalse(outcome.partial!!.toolTearOpen)
    }

    // Goal: a turn the output cap ended says so. The half-written call was read as the backend's corrupt JSON, so the
    // client was told to retry a request that meets the same cap.
    @Test
    fun `the output cap inside a tool call ends the turn on the cap, not at tool_use or an error`() = runTest {
        for (reason in listOf("length", "max_tokens")) {
            val cut = driveEvents(ev(TOOL_HALF), ev(finish(reason))) as TurnOutcome.Success
            assertTrue(cut.incomplete, reason)
            assertFalse(cut.hasToolUse, reason)
            assertTrue(cut.shape.callCut, reason)
        }
        val whole = driveEvents(ev(TOOL_HALF), ev(TOOL_REST), ev(finish("length"))) as TurnOutcome.Success
        assertTrue(whole.hasToolUse, "a call whose arguments completed before the cap still runs")
        assertFalse(whole.shape.callCut)
        val corrupt = driveEvents(ev(TOOL_HALF), ev(finish("tool_calls"))) as TurnOutcome.Failure
        assertEquals(FailureCause.Provider.ToolTear(runaway = false), corrupt.cause)
    }

    @Test
    fun `a finished stream with its bill ends without waiting for the socket to close`() = runTest {
        val upstream = flow {
            emit(ev("""{"choices":[{"delta":{"content":"done"}}]}"""))
            emit(ev("""{"choices":[{"delta":{},"finish_reason":"stop"}]}"""))
            emit(ev("""{"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":1}}"""))
            awaitCancellation()
        }
        val outcome = ChatStreamTranslator(ctx()).driveTurn(upstream, Rec()) as TurnOutcome.Success
        assertEquals(1, outcome.usage.outputTokens)
    }

    @Test
    fun `a new call reusing an open index is its own tool_use`() = runTest {
        val sink = Rec()
        val outcome = ChatStreamTranslator(ctx()).driveTurn(
            listOf(
                ev(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"Read",""" +
                        """"arguments":"{\"f\":1}"}}]}}]}""",
                ),
                ev(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_b","function":{"name":"Grep",""" +
                        """"arguments":"{\"q\":2}"}}]}}]}""",
                ),
                ev("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""),
            ).asFlow(),
            sink,
        )
        assertTrue(outcome is TurnOutcome.Success, "$outcome")
        assertEquals(listOf("call_a" to "Read", "call_b" to "Grep"), sink.toolOpens)
    }
}
