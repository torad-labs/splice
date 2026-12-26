// NEW: a client step that fails after the upstream delivered a round's terminal cuts nothing; one that fails mid-stream cuts.
package splice.codemode.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.codemode.bridge.stream.CodeModeStreams

internal class CodeModeTerminalCutTest : CodeModeStatementStreamSupport() {
    /** The posting step waits for its whole exec item, so the round is cancelled under that waiting step: mid-stream,
     *  once its first fragment reached the reader, or, when [finished], after the upstream parsed its terminal. */
    private suspend fun cutsAfterDisposal(finished: Boolean): Long = coroutineScope {
        val manager = bridge(IncrementalRuntime())
        val sink = StepSink()
        val source = GatedPost(sink)
        val streams: CodeModeStreams = manager.driver.streams
        val step = async { manager.interceptor(turn(), disableParallel = false).intercept(BASE_REQUEST, sink, source) }
        try {
            withTimeout(30_000) { source.sent[0].await() }
            val key = stateFiles.records().single().getValue("key").jsonPrimitive.content
            val record = manager.registry.recordsFor(key).single()
            val round = checkNotNull(streams.find(record))
            val watched = streams.watchCuts(key)
            if (finished) {
                source.terminalGate = CompletableDeferred()
                source.gates[1].complete(Unit)
                source.gates[2].complete(Unit)
                source.complete.complete(Unit)
                withTimeout(30_000) { source.terminalSent.await() }
            }
            round.cancel()
            streams.takeCuts(watched, emptyList()).also { source.terminalGate?.complete(Unit) }
        } finally {
            source.terminalGate?.complete(Unit)
            step.cancel()
            manager.onHeadStop()
        }
    }

    @Test
    @Timeout(60)
    fun `a step that fails between the terminal and the upstream-ended mark records no cut`() = runBlocking {
        assertEquals(0L, cutsAfterDisposal(finished = true))
    }

    @Test
    @Timeout(60)
    fun `a step that fails mid-stream still records its cut`() = runBlocking {
        assertEquals(1L, cutsAfterDisposal(finished = false))
    }
}
