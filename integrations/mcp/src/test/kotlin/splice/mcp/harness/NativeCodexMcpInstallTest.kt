package splice.mcp.harness

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

// why: far past what a shell takes to start and write one line, and short of a hung run.
private const val START_BACKSTOP_S = 30L

/** The app-server child a config write starts, when its caller goes away first. */
class NativeCodexMcpInstallTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `a caller cancelled while its child starts leaves no child behind`() = runBlocking {
        val started = home.resolve("started")
        val command = listOf("/bin/sh", "-c", "echo $$ > \"$1\"; exec sleep 60", "sh", started.toString())
        val connecting = launch {
            NativeCodexMcpRpc {}.connect(home, NativeCodexMcpRpc.LaunchContext(command), 15_000)
        }
        yield()

        // This thread is the one the caller resumes on, so holding it keeps the child's handover waiting.
        val child = processIn(started)
        connecting.cancel()
        connecting.join()

        // Its exit takes a moment to reach the system after the kill; a child nobody ends runs past this wait.
        ProcessHandle.of(child.toLong()).ifPresent { it.onExit().get(START_BACKSTOP_S, TimeUnit.SECONDS) }
        assertTrue(ProcessBuilder("kill", "-0", child).start().waitFor() != 0, "child $child still runs")
    }

    private fun processIn(file: Path): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_BACKSTOP_S)
        var text = ""
        while (!text.endsWith("\n")) {
            check(System.nanoTime() < deadline) { "the child never started" }
            if (Files.exists(file)) text = Files.readString(file) else Thread.onSpinWait()
        }
        return text.trim()
    }
}
