// The headers splice hands its own OkHttp interceptors through never reach a provider, whoever put them on the request:
// one that no attempt registered, on a turn nobody measures, is dropped like the rest.
package splice.upstream.transport

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.upstream.failure.Replies
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

private const val TOTAL_MS = 60_000L
private const val REPLY_LIMIT_BYTES = 100

class UpstreamReservedHeaderTest {

    @Test
    fun `a handoff header the turn's own headers carry never reaches the provider`() {
        val received = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            received.addAll(exchange.requestHeaders.keys.map { it.lowercase() })
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        val client = UpstreamTransport().defaultClient(TOTAL_MS)
        try {
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1/messages",
                auth = fakeAuth,
                extraHeaders = {
                    mapOf(UPSTREAM_TIMING_HEADER to "stray", UPSTREAM_BODY_HEADER to "stray", "x-team" to "blue")
                },
                replies = Replies(OpenAiReplies),
            )
            val answer = runBlocking {
                UpstreamClient(TOTAL_MS, client = client)
                    .posted(context, "{}") { it.bodyTextLimited(REPLY_LIMIT_BYTES) }
            }
            assertEquals("ok", answer)
        } finally {
            client.close()
            server.stop(0)
        }

        assertEquals(listOf("x-team"), received.filter { it.startsWith("x-splice-") || it == "x-team" })
    }
}
