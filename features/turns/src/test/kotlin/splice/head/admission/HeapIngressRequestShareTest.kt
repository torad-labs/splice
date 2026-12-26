// NEW: Dec 15, 2026 — what a client sees of the request share a daemon listener admits bodies against.
package splice.head.admission

import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.HeadVoice
import splice.core.memory.HeapBudget
import splice.core.memory.HeapWeights
import splice.http.ingress.HeapIngress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

class HeapIngressRequestShareTest {
    private val testServer = HeapIngressTestServer()

    @Test
    fun `a body is refused once the request share is full, while the ledger still has room`() = runBlocking {
        val heap = HeapBudget(256L * 1024 * 1024)
        val hold = requireNotNull(heap.requests.reserve(heap.requests.limitBytes - 128 * 1024))
        val voice = AdmissionErrorBody(HeadVoice("splice", loginCommand = null))
        val server = testServer(HeapIngress(heap, { 1024 * 1024 }, voice, bodies = heap.requests)) {
            routing { post("/") { call.respondText(call.receiveText()) } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val body = "x".repeat(64 * 1024)
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val refused = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(529, refused.statusCode(), refused.body())
                assertTrue(refused.body().contains("overloaded_error"), refused.body())
                assertTrue(heap.available.value > 32L * 1024 * 1024, "the ledger had room the share did not")

                hold.close()

                val admitted = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, admitted.statusCode(), admitted.body())
                assertEquals(body, admitted.body(), "the freed share let the same body through the same listener")
            }
        } finally {
            server.stop(0, 1000)
            hold.close()
        }
    }

    @Test
    fun `a body that alone outweighs the request share is still admitted`() = runBlocking {
        val heap = HeapBudget(256L * 1024 * 1024)
        val body = "x".repeat(12 * 1024 * 1024)
        assertTrue(HeapWeights.request(body.length.toLong()) > heap.requests.limitBytes, "heavier than the share")
        val voice = AdmissionErrorBody(HeadVoice("splice", loginCommand = null))
        val server = testServer(HeapIngress(heap, { 32 * 1024 * 1024 }, voice, bodies = heap.requests)) {
            routing { post("/") { call.respondText(call.receiveText().length.toString()) } }
        }
        server.start(false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { client ->
                val admitted = client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, admitted.statusCode(), admitted.body())
                assertEquals(body.length.toString(), admitted.body())
            }
        } finally {
            server.stop(0, 1000)
        }
    }
}
