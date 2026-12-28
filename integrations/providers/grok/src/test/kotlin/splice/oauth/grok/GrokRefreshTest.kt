// The grok token refresh is one exchange per call (failure-handling slice 4): one POST, read as granted, refused for
// good (401, 403, invalid_grant), denied, or unavailable (429, 500, 502, 503, 504), which the turn's retry engine asks
// again 2 s and 4 s later. What the token endpoint hears is what these rows assert. MockEngine, no network.
package splice.oauth.grok

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.RefreshAttempt
import splice.core.util.LogSink

private const val TOKEN_URL = "https://auth.x.ai/token"

class GrokRefreshTest {
    private val grokRefresh = GrokRefresh(LogSink {})

    private fun clientOver(engine: MockEngine) = HttpClient(engine)

    @Test
    fun `a 200 grants the rotated tokens`() = runTest {
        val engine = MockEngine {
            respond(
                """{"access_token":"new-access","refresh_token":"new-refresh"}""",
                HttpStatusCode.OK,
                headersOf(),
            )
        }
        val result = grokRefresh.refresh(TOKEN_URL, "old-refresh", clientOver(engine))
        val granted = result as RefreshAttempt.Granted
        assertEquals("new-access", granted.tokens.accessToken)
        assertEquals("new-refresh", granted.tokens.refreshToken)
    }

    @Test
    fun `failed refresh logs status without exposing response body`() = runTest {
        val secret = "vendor-secret-response-value"
        val engine = MockEngine {
            respond(
                """{"error":"invalid_grant","detail":"$secret"}""",
                HttpStatusCode.BadRequest,
                headersOf(),
            )
        }
        val logged = StringBuilder()
        GrokRefresh(LogSink { logged.append(it) })
            .refresh(TOKEN_URL, "dead-refresh", clientOver(engine))
        assertTrue(logged.contains("HTTP 400"), "status must remain diagnosable: $logged")
        assertTrue(!logged.contains(secret), "response body must not reach the log: $logged")
    }
}
