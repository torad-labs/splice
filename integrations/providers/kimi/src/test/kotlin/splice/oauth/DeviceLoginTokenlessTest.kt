// DR-172: the device-authorization flow carried the IDENTICAL defect to OAuthLoginFlow — an HTTP
// 200 from the token endpoint was the whole test, so a body with no access token ended the poll as
// a SUCCESS over an empty credential. Both flows now go through LoginIo.persistIfSignedIn.
//
// This file is also the device flow's FIRST test. It exists because DR-172 changed that flow's
// behaviour (a tokenless 200 is now ABORT rather than SUCCESS), and a behaviour change in a login
// path with nothing exercising it is exactly the unearned claim this campaign keeps finding.
package splice.oauth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.oauth.kimi.LoginKimi
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

class DeviceLoginTokenlessTest {

    private fun runFlow(
        server: HttpServer,
        authPath: Path,
        waiter: Waiter = Waiter { },
        account: OAuthLoginAccount? = null,
        afterPersist: DeviceLoginFinalizer = DeviceLoginFinalizer { _, _ -> },
    ): Pair<Boolean, String> {
        val out = StringBuilder()
        val browser = RecordingBrowserOpener()
        return try {
            // A no-op waiter: the RFC 8628 interval is not what this arm is about, and without the
            // seam the arm would spend real seconds sleeping.
            val ok = runBlocking {
                DeviceLoginFlow(TerminalOutput { out.appendLine(it) }, browser)
                    .run(deviceSpec(server, authPath, account, afterPersist), waiter)
            }
            assertEquals(listOf("http://127.0.0.1:${server.address.port}/verify"), browser.urls)
            assertTrue(out.toString().contains("open the URL above to finish signing in"))
            ok to out.toString()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an aborted Kimi flow holds its ordinal while running then releases it`(@TempDir tmp: Path) = runBlocking {
        val primary = tmp.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val firstAccount = requireNotNull(LoginKimi().spec("kimi", primary, "auto").account)
        val server = deviceProvider("{}")
        val browser = RecordingBrowserOpener()
        val waiterEntered = CompletableDeferred<Unit>()
        val releaseWaiter = CompletableDeferred<Unit>()
        val running = async(Dispatchers.Default) {
            DeviceLoginFlow(TerminalOutput {}, browser).run(
                deviceSpec(server, primary, firstAccount),
                waiter = Waiter {
                    waiterEntered.complete(Unit)
                    releaseWaiter.await()
                },
            )
        }
        try {
            waiterEntered.await()
            val whileRunning = requireNotNull(LoginKimi().spec("kimi", primary, "auto").account)
            try {
                assertEquals("kimi-3", whileRunning.resolvedLabel(), "kimi-2 must stay leased before consent")
            } finally {
                SignInPersistence().release(whileRunning)
            }

            releaseWaiter.complete(Unit)
            assertFalse(running.await())
            assertEquals(listOf("http://127.0.0.1:${server.address.port}/verify"), browser.urls)
            val afterAbort = requireNotNull(LoginKimi().spec("kimi", primary, "auto").account)
            try {
                assertEquals("kimi-2", afterAbort.resolvedLabel(), "aborting the flow must release its lease")
            } finally {
                SignInPersistence().release(afterAbort)
            }
        } finally {
            releaseWaiter.complete(Unit)
            running.cancel()
            server.stop(0)
        }
    }

    // DR-190 (DR-177's unenumerated fifth site): expires_in and interval come off the wire. A value that
    // does not fit in milliseconds wrapped `now + expiresInS * 1000` negative, so the poll never ran and
    // every attempt was EXPIRED before the first token request; the same product on the interval made
    // the wait negative. The deadline now degrades the way DR-177's credential expiry does.
    @Test
    fun `an expires_in past the millisecond range still polls and signs in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(deviceProvider(TOKEN, DeviceAnswers(expiresIn = Long.MAX_VALUE)), authPath)

        assertTrue(ok, "an unrepresentable lifetime is not an instant expiry: $printed")
        assertTrue(Files.exists(authPath), printed)
    }

    @Test
    fun `an interval past the millisecond range waits a bounded, non-negative time`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val waits = mutableListOf<Long>()
        val (ok, printed) = runFlow(
            deviceProvider(TOKEN, DeviceAnswers(interval = Long.MAX_VALUE)),
            authPath,
            waiter = Waiter { waits += it },
        )

        assertTrue(ok, printed)
        assertTrue(waits.isNotEmpty(), "the poll must have waited at least once")
        assertTrue(waits.all { it in 0L..MAX_POLL_WAIT_MS }, "every wait must be bounded and non-negative: $waits")
    }

    @Test
    fun `a successful device login invokes the post-persist finalizer`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        var ran = 0
        val (ok, printed) = runFlow(
            deviceProvider(TOKEN),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> ran += 1 },
        )
        assertTrue(ok, printed)
        assertEquals(1, ran, printed)
    }

    @Test
    fun `a tokenless 200 does not invoke the post-persist finalizer`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        var ran = 0
        val (ok, printed) = runFlow(
            deviceProvider("{}"),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> ran += 1 },
        )
        assertFalse(ok, printed)
        assertEquals(0, ran, printed)
    }

    // V4-118: the finalizer is best-effort AFTER the credential is persisted — an IOException is the
    // only failure mode the sibling arm above exercises, and runCatchingCancellable also captures
    // SerializationException and IllegalArgumentException. An IllegalStateException (the muse mint's
    // error() shape) is outside that capture set, so a finalizer throwing it must still leave the
    // credential in place and yield SUCCESS, not abort the login.
    @Test
    fun `a finalizer throwing an IllegalStateException still yields SUCCESS`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(
            deviceProvider(TOKEN),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> throw java.lang.IllegalStateException("mint exploded") },
        )
        assertTrue(ok, printed)
        assertTrue(Files.exists(authPath), printed)
        assertTrue(printed.contains("post-login step failed"), printed)
    }
}

private const val TOKEN = """{"access_token":"tok_device"}"""

// One hour, the cap DeviceLoginFlow applies to a wire interval before multiplying it into milliseconds.
private const val MAX_POLL_WAIT_MS = 3_600_000L
