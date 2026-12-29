// An attach to a Codex home whose control socket takes the connection and then says nothing, as a stopped app-server's
// does: the attach ends with why, instead of waiting for as long as the socket stays open.
package splice.sessions.peerhost.codex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.codex.CodexBinding
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path

class CodexAttachDeadlineTest {
    @Test
    fun `an attach to an app-server that never opens the WebSocket ends with why`(@TempDir home: Path) = runBlocking {
        val socket = Files.createDirectories(home.resolve("app-server-control")).resolve("app-server-control.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { silent ->
            silent.bind(UnixDomainSocketAddress.of(socket))
            val binding = CodexBinding("019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f", home.toString(), null)

            val reason = withTimeout(TEST_DEADLINE_MS) { CodexAppServers(Dispatchers.IO).unreachable(binding) }

            assertEquals("the app-server at ${socket.toRealPath()} did not open a WebSocket", reason)
        }
    }
}

private const val TEST_DEADLINE_MS = 20_000L
