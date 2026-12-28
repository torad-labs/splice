package splice.http

import io.ktor.client.request.get
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.http.HttpClient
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
}
