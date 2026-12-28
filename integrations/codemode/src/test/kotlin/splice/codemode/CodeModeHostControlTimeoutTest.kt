// NEW: unanswered host control requests retain their charges only until a drained host is replaced.
package splice.codemode

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.codemode.host.HostLaunch
import splice.codemode.host.PoolLimits
import splice.core.util.LogSink
import splice.upstream.codemode.CodeModeStep
import splice.upstream.failure.CodeModeStartException
import java.util.concurrent.ConcurrentLinkedQueue

@Timeout(30)
class CodeModeHostControlTimeoutTest {
    @Test
    fun `an engine control deadline quarantines an unanswered open before its retry can reuse the host`() =
        runBlocking {
            val processes = ConcurrentLinkedQueue<SilentHostCloseProcess>()
            val messages = ConcurrentLinkedQueue<String>()
            JvmCodeModeRuntime(
                limits = PoolLimits(maxWorkers = 1),
                launch = HostLaunch(
                    startTimeoutMs = 300,
                    spawn = WorkerSpawn {
                        SilentHostCloseProcess().also { process ->
                            process.holdEngineOpen = processes.isEmpty()
                            processes.add(process)
                        }
                    },
                ),
            ).also { it.observeHostLifecycle(LogSink(messages::add)) }.use { runtime ->
                assertThrows(CodeModeStartException::class.java) {
                    runBlocking { runtime.startSession("hung", "return 'never';", emptySet()) }
                }
                withTimeout(5_000) { while (messages.none { it.contains("marked for replacement") }) yield() }
                HostLifecycleAwait.ended(messages)
                val retry = runtime.startSession("hung", "return 'fixture';", emptySet())
                assertEquals("fixture", (retry.advance() as CodeModeStep.Completed).output)
                assertEquals(
                    2,
                    processes.size,
                    "The retry must boot a replacement instead of rejoining the unanswered open",
                )
            }
        }
}
