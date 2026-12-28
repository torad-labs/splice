// NEW: parked script contexts share one prewarmed host, never one process or permit per script.
package splice.codemode

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.codemode.host.HostLaunch
import splice.upstream.codemode.CodeModeStep
import java.util.concurrent.atomic.AtomicInteger

class CodeModeSharedHostTest {
    private val testClasspath = checkNotNull(System.getProperty("codeMode.testClasspath"))

    @Test
    @Timeout(60)
    fun `the second script reuses the booted host and measures its start cost`() = runBlocking {
        val processes = AtomicInteger()
        JvmCodeModeRuntime(
            launch = HostLaunch(
                classpath = testClasspath,
                spawn = WorkerSpawn { builder ->
                    processes.incrementAndGet()
                    builder.start()
                },
            ),
        ).use { runtime ->
            val first = System.nanoTime()
            val firstCell = runtime.start("return \"first\";", emptySet())
            assertEquals("first", (firstCell.advance() as CodeModeStep.Completed).output)
            val firstMs = (System.nanoTime() - first) / 1_000_000
            val second = System.nanoTime()
            val secondCell = runtime.start("return \"second\";", emptySet())
            assertEquals("second", (secondCell.advance() as CodeModeStep.Completed).output)
            val secondMs = (System.nanoTime() - second) / 1_000_000
            println("code-mode boot receipt: first_ms=$firstMs second_ms=$secondMs processes=${processes.get()}")
            assertEquals(1, processes.get(), "a second script must never pay for another JVM boot")
        }
    }
}
