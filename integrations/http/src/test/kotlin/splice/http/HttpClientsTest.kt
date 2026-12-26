package splice.http

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class HttpClientsTest {
    @Test
    fun `jdk factory applies redirect policy and connect timeout`() {
        val clients = HttpClients()
        val defaultClient = clients.jdk()
        assertEquals(HttpClient.Redirect.NEVER, defaultClient.followRedirects())
        assertEquals(true, defaultClient.connectTimeout().isEmpty)

        val configured = clients.jdk(HttpClient.Version.HTTP_1_1, Duration.ofSeconds(3), HttpClient.Redirect.NORMAL)
        assertEquals(HttpClient.Version.HTTP_1_1, configured.version())
        assertEquals(HttpClient.Redirect.NORMAL, configured.followRedirects())
        assertEquals(Duration.ofSeconds(3), configured.connectTimeout().orElseThrow())
    }

    @Test
    fun `jdk and ktor Java factories talk to a loopback HTTP server`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { exchange ->
            val payload = "hello".toByteArray()
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/ok"
            val clients = HttpClients()

            val jdkReply = clients.jdk(connectTimeout = Duration.ofSeconds(2)).send(
                HttpRequest.newBuilder(URI(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, jdkReply.statusCode())
            assertEquals("hello", jdkReply.body())

            clients.ktorJava(timeoutMs = 2_000L).use { ktor ->
                val ktorReply = ktor.get(url)
                assertEquals(HttpStatusCode.OK, ktorReply.status)
                assertEquals("hello", ktorReply.bodyAsText())
            }
        } finally {
            server.stop(0)
        }
    }
}
