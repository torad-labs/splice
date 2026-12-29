// NEW: V4-132 — the console's off-request login seam. When [LoginObserver] is present, the device
// flow reports its user code and verification link THROUGH it instead of printing to a terminal
// nobody is watching and opening a browser on the daemon's own (often headless) desktop — the same
// discipline OAuthLoginFlow's observer branch keeps for the browser flow.
package splice.oauth

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class DeviceLoginObserverTest {
    private val observed = DeviceAnswers(userCode = "WXYZ-1234")

    private class RecordingObserver : LoginObserver {
        val detail = AtomicReference<LoginAnnouncement?>(null)
        override fun announced(detail: LoginAnnouncement) {
            this.detail.set(detail)
        }
    }

    @Test
    fun `a failed device poll reports the HTTP status without echoing provider text or codes`(@TempDir tmp: Path) {
        val account = OAuthLoginAccount(AuthKind.KimiOAuth, primary = true, label = null)
        val refusal = """{"error":"private-code","error_description":"private-body"}"""
        val server = deviceProvider(refusal, observed.copy(status = 400))
        val spec = deviceSpec(server, tmp.resolve("auth.json"), account)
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
        val server = deviceProvider("""{"access_token":"tok_observed"}""", observed)
        val browser = RecordingBrowserOpener()
        val observer = RecordingObserver()
        val out = StringBuilder()
        val flow = DeviceLoginFlow(TerminalOutput { out.appendLine(it) }, browser)
        val ok = try {
            runBlocking { flow.run(deviceSpec(server, authPath), Waiter {}, observer) }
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
        val server = deviceProvider("""{"access_token":"tok_observed"}""", observed.copy(complete = complete))
        val observer = RecordingObserver()
        val ok = try {
            runBlocking {
                DeviceLoginFlow(TerminalOutput { }, RecordingBrowserOpener())
                    .run(deviceSpec(server, tmp.resolve("auth.json")), Waiter {}, observer)
            }
        } finally {
            server.stop(0)
        }

        assertTrue(ok)
        assertEquals(LoginAnnouncement(browserUrl = complete), observer.detail.get())
    }
}
