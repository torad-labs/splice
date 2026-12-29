// An attach asks an app-server about its thread while nobody reads the notifications, and a busy app-server sends them
// for every thread and every piece of every turn. The attach gets its answer, and what is kept is the thread's own life.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.codex.CodexBinding
import java.io.OutputStream
import java.nio.file.Path

private const val THREAD = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"

class CodexNotificationBacklogTest {
    /** Two thousand pieces of an answer, a hundred status changes each of another thread and of this one, its close. */
    private fun busy(server: CodexStandInAppServer, output: OutputStream) {
        val piece = "x".repeat(4_096)
        repeat(2_000) {
            tell(server, output, "item/agentMessage/delta", """{"threadId":"$THREAD","delta":"$piece"}""")
        }
        repeat(100) {
            tell(server, output, "thread/status/changed", """{"threadId":"other","status":{"type":"idle"}}""")
            tell(server, output, "thread/status/changed", """{"threadId":"$THREAD","status":{"type":"idle"}}""")
        }
        tell(server, output, "thread/closed", """{"threadId":"$THREAD"}""")
        tell(server, output, "thread/closed", """{"threadId":"other"}""")
    }

    private fun tell(server: CodexStandInAppServer, output: OutputStream, method: String, params: String) {
        server.send(output, """{"jsonrpc":"2.0","method":"$method","params":$params}""")
    }

    @Test
    fun `an attach to a busy app-server is answered and keeps only the latest of its own thread's life`(
        @TempDir home: Path,
    ) = runBlocking {
        val socket = home.resolve("app-server-control/app-server-control.sock")
        CodexStandInAppServer(socket, THREAD, beforeReading = { output -> busy(this, output) }).use {
            val binding = CodexBinding(THREAD, home.toString(), null)
            val opened = CodexAppServers(Dispatchers.IO).open(binding)
            val thread = assertInstanceOf(CodexOpen.Open::class.java, opened).thread
            val reading = async(Dispatchers.IO) { thread.read() }
            val greeting = withTimeout(TEST_DEADLINE_MS) { thread.greet() }
            thread.close()
            withTimeout(TEST_DEADLINE_MS) { reading.await() }

            assertEquals(CodexGreeting.Loaded("idle"), greeting)
            val kept = thread.notifications.toList()
            assertEquals(List(31) { "thread/status/changed" } + "thread/closed", kept.map { it.method })
            assertEquals(List(32) { true }, kept.map { thread.mine(it.params) })
        }
    }
}

private const val TEST_DEADLINE_MS = 20_000L
