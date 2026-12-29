// NEW: a failed cancellation-state save cannot replace the original cancellation signal.
package splice.codemode.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep

class CodexCodeModeCancellationPersistenceTest : CodeModeBridgeTestSupport() {
    @Test
    fun `runtime startup cancellation survives failed lost-state save`() = runTest {
        val cancellation = CancellationException("original startup cancellation")
        val runtime = CancellingRuntime(stateFiles, cancellation, cancelAt = 0)
        val manager = bridge(runtime)
        assertCancelled(cancellation) { firstTurn(manager) }
        assertTrue(manager.registry.startup.entries.isEmpty(), "a cancelled start releases its admission")
        assertEquals(1, runtime.starts)
        assertEquals(0, runtime.cell.advances)
    }

    @Test
    fun `initial cell cancellation survives failed save and closes attached cell`() = runTest {
        val cancellation = CancellationException("original initial advance cancellation")
        val runtime = CancellingRuntime(stateFiles, cancellation, cancelAt = 1)
        assertCancelled(cancellation) { firstTurn(bridge(runtime)) }
        assertTrue(runtime.cell.closed)
        assertEquals(1, runtime.cell.advances)
    }

    @Test
    fun `resumed cell cancellation survives failed save and closes attached cell`() = runTest {
        val cancellation = CancellationException("original resumed advance cancellation")
        val runtime = CancellingRuntime(stateFiles, cancellation, cancelAt = 2)
        val manager = bridge(runtime)
        val id = firstTurn(manager).tools.single().id
        assertCancelled(cancellation) {
            manager.interceptor(turn(id, "result"), disableParallel = false)
                .intercept(requestWithResult(id, "result"), RecordingSink()) { error("must not post") }
        }
        assertTrue(runtime.cell.closed)
        assertEquals(2, runtime.cell.advances)
        assertEquals(1, runtime.starts)
    }

    /** The conversation's opening turn, whose model calls one script. */
    private suspend fun firstTurn(manager: CodexCodeModeBridge): RecordingSink {
        val sink = RecordingSink()
        manager.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, sink) { RoundResult.Outcome(outerOutcome()) }
        return sink
    }

    private suspend fun assertCancelled(expected: CancellationException, request: suspend () -> Unit) {
        var caught: CancellationException? = null
        try {
            request()
        } catch (error: CancellationException) {
            caught = error
        }
        assertTrue(sameFailure(expected, caught), "the original cancellation survives: $caught")
    }

    private class CancellingRuntime(
        private val state: CodeModeStateFiles,
        private val cancellation: CancellationException,
        private val cancelAt: Int,
    ) : CodeModeRuntime {
        var starts = 0
        val cell = CancellingCell()

        override suspend fun start(
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
        ): CodeModeCell {
            starts++
            if (cancelAt == 0) failSaveAndCancel()
            return cell
        }

        override fun close() = cell.close()

        private fun failSaveAndCancel(): Nothing {
            state.block()
            throw cancellation
        }

        inner class CancellingCell : CodeModeCell {
            var advances = 0
            var closed = false
            override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
                advances++
                if (advances == cancelAt) failSaveAndCancel()
                return CodeModeStep.Calls(listOf(CodeModeCall("read", "Read", JsonObject(emptyMap()))))
            }

            override fun close() {
                closed = true
            }
        }
    }
}
