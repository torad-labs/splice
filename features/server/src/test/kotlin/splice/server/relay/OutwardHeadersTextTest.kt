// What a request bound for a provider's server prints as. It holds the provider's own key, and a request that ends up in
// a log line or an exception's message must not put that key in a file.
package splice.server.relay

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receive
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.OutwardAsk
import splice.core.util.LogSink
import splice.server.profile.ServerKeys
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

private const val PROVIDER_KEY = "provider-key-never-printed"

internal class OutwardHeadersTextTest {
    @Test
    fun `a request bound for a provider prints which headers it carries and not the provider's key`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val bound = ProviderBound(ServerKeys(dir.resolve("keys.json"), Dispatchers.IO), LogSink { })
        val own = mapOf("Authorization" to "Bearer $PROVIDER_KEY")
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post("/ask") {
                    val ask = OutwardAsk(call.receive<ByteArray>(), bound.headers(call, listOf("x-team-tag"), own))
                    // The key goes on; only the text leaves it out.
                    assertEquals(own, ask.headers.own)
                    call.respondText(ask.toString())
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/ask"))
                .header("x-team-tag", "blue")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build()
            val reply = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, reply.statusCode(), reply.body())
            assertFalse(PROVIDER_KEY in reply.body(), reply.body())
            assertTrue("x-team-tag" in reply.body() && "Authorization" in reply.body(), reply.body())
        } finally {
            server.stop()
        }
    }
}
