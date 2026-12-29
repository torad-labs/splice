package splice.control.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.control.mcp.compact.JdkCompactHttpExchange
import java.net.InetAddress
import java.net.ServerSocket

// why: far past what closing a local connection takes, and far short of the hang it catches.
private const val HANG_BACKSTOP_S = 30L
private const val READ_WAIT_MS = 10_000

/** The real HTTP client behind /mcp/compact, against an upstream that takes a request and never answers it. */
class McpCompactHttpExchangeTest {
    @Test
    @Timeout(HANG_BACKSTOP_S)
    fun `a request its caller gave up on closes its connection`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = READ_WAIT_MS
            val url = "http://127.0.0.1:${server.localPort}/mcp"
            val asked = async(Dispatchers.IO) {
                JdkCompactHttpExchange().exchange("POST", url, emptyMap(), "{}") { false }
            }
            server.accept().use { connection ->
                connection.soTimeout = READ_WAIT_MS
                val sent = connection.getInputStream()
                assertEquals('P'.code, sent.read(), "the request reached the upstream")

                asked.cancelAndJoin()

                // A connection left open ends this read with a SocketTimeoutException instead.
                assertEquals(-1, generateSequence { sent.read() }.first { it < 0 })
            }
        }
    }
}
