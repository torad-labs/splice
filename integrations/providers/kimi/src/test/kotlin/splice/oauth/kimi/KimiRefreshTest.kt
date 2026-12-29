// The Kimi token refresh is one exchange per call (failure-handling slice 4): one POST, read as granted, refused for
// good (401, 403, invalid_grant), denied, or unavailable (429, 500, 502, 503, 504), which the turn's retry engine asks
// again 2 s and 4 s later. What the token endpoint hears is what these rows assert. MockEngine, no network.
package splice.oauth.kimi

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import splice.core.auth.RefreshAttempt
import splice.core.util.LogSink
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val TOKEN_URL = "https://auth.kimi.com/token"

class KimiRefreshTest {
    private val kimiRefresh = KimiRefresh(LogSink {})

    private fun clientOver(engine: MockEngine) = HttpClient(engine)

    private val identityHeaders = mapOf("X-Msh-Device-Id" to "device-123")

    @Test
    fun `a 200 grants the rotated tokens, and the identity headers ride on the POST`() = runTest {
        val seenDeviceHeaders = mutableListOf<String?>()
        val engine = MockEngine { request ->
            seenDeviceHeaders.add(request.headers["X-Msh-Device-Id"])
            respond(
                """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":"3600"}""",
                HttpStatusCode.OK,
                headersOf(),
            )
        }
        val result = kimiRefresh.refresh(TOKEN_URL, "old-refresh", identityHeaders, clientOver(engine))
        val granted = result as RefreshAttempt.Granted
        assertEquals("new-access", granted.tokens.accessToken)
        assertEquals("new-refresh", granted.tokens.refreshToken)
        assertEquals(listOf("device-123"), seenDeviceHeaders)
    }

    @Test
    fun `a send that throws reaches the caller after one request`() = runTest {
        val heard = AtomicInteger()
        val engine = MockEngine {
            heard.incrementAndGet()
            throw IOException("connection reset")
        }
        val thrown = runCatching { kimiRefresh.refresh(TOKEN_URL, "refresh", identityHeaders, clientOver(engine)) }
        val reset = generateSequence(thrown.exceptionOrNull()) { it.cause }
            .find { it is IOException && it.message == "connection reset" }
        assertNotNull(reset, "the throw is the caller's to read: $thrown")
        assertEquals(1, heard.get())
    }
}
