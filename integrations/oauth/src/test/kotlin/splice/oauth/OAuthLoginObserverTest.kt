// NEW: V4-132 — the console's off-request login seam, browser side. When [LoginObserver] is
// present, OAuthLoginFlow reports the authorize URL through it instead of opening a browser on the
// daemon's own (often headless) desktop — awaitCode's branch. The observer fires before the
// loopback callback is awaited, so this drives the flow to completion with a real GET against the
// loopback listener, the same shape a browser redirect would produce.
package splice.oauth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import java.nio.file.Files
import java.nio.file.Path

private const val TIMEOUT_MS = 10_000L

class OAuthLoginObserverTest {

    @Test
    fun `an observed browser login reports the authorize URL through the observer, then completes on the callback`(
        @TempDir tmp: Path,
    ) {
        val redirectPort = TestPorts.reserve()
        val tokenServer = TokenServer("""{"access_token":"tok_observed_browser"}""")
        val observer = RecordingObserver()
        val authorizeUrl = "http://127.0.0.1/unused?state=s1"
        val spec = LoginSpec(
            head = "probe",
            authorizeUrl = authorizeUrl,
            callback = LoopbackCallback(port = redirectPort, path = "/cb", expectedState = "s1"),
            exchange = TokenExchange(
                url = tokenServer.url,
                form = { code -> "code=$code" },
                toAuthJson = { body -> AuthJsonResult.Credential(Json.parseToJsonElement(body).jsonObject) },
            ),
            authPath = tmp.resolve("auth.json"),
        )
        val client = HttpClient(CIO)

        val ok = try {
            runBlocking {
                val running = async(Dispatchers.IO) { OAuthLoginFlow(TerminalOutput {}).run(spec, observer) }
                assertEquals(authorizeUrl, withTimeout(TIMEOUT_MS) { observer.awaitAnnouncement() }.browserUrl)
                withTimeout(TIMEOUT_MS) {
                    client.get("http://127.0.0.1:$redirectPort/cb?code=the-code&state=s1")
                }
                running.await()
            }
        } finally {
            client.close()
            tokenServer.close()
        }

        assertTrue(ok, "the observed flow must complete exactly as a browser-driven one would")
        assertTrue(Files.exists(spec.authPath), "the credential is still persisted")
    }
}
