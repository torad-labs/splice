// NEW: V4-132 — the console's off-request login seam. When [LoginObserver] is present, the device
// flow reports its user code and verification link THROUGH it instead of printing to a terminal
// nobody is watching and opening a browser on the daemon's own (often headless) desktop — the same
// discipline OAuthLoginFlow's observer branch keeps for the browser flow. This mirrors
// DeviceLoginTokenlessTest's loopback fixture, observer-only.
package splice.oauth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.provider.kimi.KimiOAuth
import splice.upstream.Waiter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class DeviceLoginObserverTest {

    private class RecordingBrowserOpener : BrowserOpener {
        val urls = mutableListOf<String>()
        override fun open(url: String): Boolean {
            urls.add(url)
            return false
        }
    }

    private class RecordingObserver : LoginObserver {
        val detail = AtomicReference<LoginAnnouncement?>(null)
        override fun announced(detail: LoginAnnouncement) {
            this.detail.set(detail)
        }
    }

    /** [complete] is the link carrying the code, as Kimi and Meta send it, or "" for a provider that sends none. */
    private fun serving(tokenBody: String, complete: String = "", status: Int = 200): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/device") { ex ->
            val body = """
                {"user_code":"WXYZ-1234","device_code":"dev-code",
                 "verification_uri":"http://127.0.0.1:${server.address.port}/verify","verification_uri_complete":"$complete",
                 "expires_in":30,"interval":0}
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/token") { ex ->
            val body = tokenBody.toByteArray()
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }

    private fun specFor(server: HttpServer, authPath: Path): DeviceLoginSpec {
        val oauth = KimiOAuth()
        return DeviceLoginSpec(
            head = "probe",
            client = DeviceClient(
                id = "cid",
                headers = emptyMap(),
            ),
            deviceAuth = DeviceAuthEndpoint(
                url = "http://127.0.0.1:${server.address.port}/device",
                form = DeviceAuthForm { oauth.kimiDeviceAuthorizationForm(it) },
                parse = DeviceAuthParse { body ->
                    val parsed = oauth.parseKimiDeviceAuthorization(body)
                    DeviceAuthorization(
                        userCode = parsed.userCode,
                        deviceCode = parsed.deviceCode,
                        verificationUri = parsed.verificationUri,
                        verificationUriComplete = parsed.verificationUriComplete,
                        expiresInS = parsed.expiresInS,
                        intervalS = parsed.intervalS,
                    )
                },
            ),
            tokenEndpoint = DeviceTokenEndpoint(
                url = "http://127.0.0.1:${server.address.port}/token",
                pollForm = TokenPollForm { code, id -> oauth.kimiTokenPollForm(code, id) },
                toAuthJson = { body ->
                    val token = Regex(""""access_token"\s*:\s*"([^"]*)"""").find(body)?.groupValues?.get(1).orEmpty()
                    AuthJsonResult.Credential(buildJsonObject { put("access_token", JsonPrimitive(token)) })
                },
            ),
            authPath = authPath,
        )
    }

    @Test
    fun `a failed device poll reports the HTTP status without echoing provider text or codes`(@TempDir tmp: Path) {
        val account = OAuthLoginAccount(AuthKind.KimiOAuth, primary = true, label = null)
        val server = serving("""{"error":"private-code","error_description":"private-body"}""", status = 400)
        val spec = specFor(server, tmp.resolve("auth.json")).copy(account = account)
        try {
            val flow = DeviceLoginFlow(TerminalOutput {}, RecordingBrowserOpener())
            assertFalse(runBlocking { flow.run(spec, Waiter {}, RecordingObserver()) })
            assertEquals("device login failed (HTTP 400)", account.refusal())
            assertFalse(Files.exists(spec.authPath))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an observed device login reports the code through the observer, never the terminal or a browser`(
        @TempDir tmp: Path,
    ) {
        val authPath = tmp.resolve("auth.json")
        val server = serving("""{"access_token":"tok_observed"}""")
        val browser = RecordingBrowserOpener()
        val observer = RecordingObserver()
        val out = StringBuilder()
        val flow = DeviceLoginFlow(TerminalOutput { out.appendLine(it) }, browser)
        val ok = try {
            runBlocking { flow.run(specFor(server, authPath), Waiter {}, observer) }
        } finally {
            server.stop(0)
        }

        assertTrue(ok, out.toString())
        assertEquals("WXYZ-1234", observer.detail.get()?.userCode)
        assertEquals(
            "http://127.0.0.1:${server.address.port}/verify",
            observer.detail.get()?.verificationUri,
        )
        assertTrue(browser.urls.isEmpty(), "an observed login must never open a browser on the daemon's desktop")
        assertFalse(
            out.toString().contains("open the URL above"),
            "an observed login must not print to a terminal nobody is watching: $out",
        )
        assertTrue(Files.exists(authPath), "the credential is still persisted exactly as an unobserved login")
    }

    /** Nov 17, 2026: Kimi and Meta send a link that carries the code, and their own CLIs only ask the person to approve
     *  on that page. The console is handed that link as a page that finishes by itself, with no code to enter. */
    @Test
    fun `an observed device login whose link carries the code is announced as a page to approve, with no code`(
        @TempDir tmp: Path,
    ) {
        val complete = "https://auth.example.invalid/device?user_code=WXYZ-1234"
        val server = serving("""{"access_token":"tok_observed"}""", complete)
        val observer = RecordingObserver()
        val ok = try {
            runBlocking {
                DeviceLoginFlow(TerminalOutput { }, RecordingBrowserOpener())
                    .run(specFor(server, tmp.resolve("auth.json")), Waiter {}, observer)
            }
        } finally {
            server.stop(0)
        }

        assertTrue(ok)
        assertEquals(LoginAnnouncement(browserUrl = complete), observer.detail.get())
    }
}
