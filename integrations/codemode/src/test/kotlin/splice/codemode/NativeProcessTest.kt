package splice.codemode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import kotlin.time.Duration.Companion.seconds

// Native stdio and process completion advance on wall time. Keep the whole test and
// its child observations off the virtual scheduler so real IPC gets time to answer.
internal fun nativeProcessTest(test: suspend CoroutineScope.() -> Unit): Unit = runTest(timeout = 30.seconds) {
    withContext(Dispatchers.Default, test)
}

// Leave the script blocked in Read until the test releases it. Consume the initial execution's
// yield so the next observation really dispatches a new wait, however slowly the JVM runs.
internal suspend fun NativeCodeModeCell.pauseAtRead(prefix: String): CodeModeResult {
    val read = (advance() as CodeModeStep.Calls).calls.single()
    assertEquals("Read", read.name)
    yieldObservation()
    val paused = observe(OBSERVER_WAIT_MS) as CodeModeStep.Yielded
    assertEquals(cellId, paused.cellId)
    assertEquals(prefix, paused.output)
    return CodeModeResult(read.id, "resume")
}

// Longer than nativeProcessTest's 30s guard. A natural timeout must never pass for preemption.
internal const val OBSERVER_WAIT_MS = 60_000L
