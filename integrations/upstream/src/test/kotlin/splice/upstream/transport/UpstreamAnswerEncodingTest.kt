// Every upstream answer is asked for uncompressed: splice's event reader decodes no content encoding. A provider's own
// headers may spell Accept-Encoding in more than one casing, in any order, and none of them may reach the wire.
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

class UpstreamAnswerEncodingTest {

    @Test
    fun `the upstream is asked for an uncompressed answer however the provider's headers spell the encoding`() {
        val asked = CopyOnWriteArrayList<List<String>>()
        val teams = CopyOnWriteArrayList<List<String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            asked += exchange.requestHeaders["Accept-Encoding"].orEmpty().toList()
            teams += exchange.requestHeaders["x-team"].orEmpty().toList()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        val client = UpstreamTransport().defaultClient(TOTAL_MS)
        val spellings: List<Map<String, String>> = listOf(
            linkedMapOf("Accept-Encoding" to "br", "accept-encoding" to "gzip"),
            linkedMapOf("accept-encoding" to "gzip", "Accept-Encoding" to "br"),
            linkedMapOf("ACCEPT-ENCODING" to "gzip"),
            emptyMap(),
        )
        try {
            for (spelling in spellings) {
                val context = PostContext(
                    url = "http://127.0.0.1:${server.address.port}/v1/messages",
                    auth = fakeAuth,
                    extraHeaders = { mapOf("X-Team" to "configured") + spelling + ("x-team" to "forwarded") },
                    replies = Replies(OpenAiReplies),
                )
                runBlocking {
                    val answer = UpstreamClient(TOTAL_MS, client = client)
                        .posted(context, "{}") { it.bodyTextLimited(REPLY_LIMIT_BYTES) }
                    assertEquals("ok", answer)
                }
            }
        } finally {
            client.close()
            server.stop(0)
        }

        assertEquals(spellings.map { listOf("identity") }, asked.toList())
        assertEquals(spellings.map { listOf("forwarded") }, teams.toList(), "any other header keeps its last value")
    }
}
