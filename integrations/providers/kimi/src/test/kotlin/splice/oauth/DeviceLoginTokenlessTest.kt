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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.oauth.kimi.LoginKimi
import splice.provider.kimi.KimiOAuth
import splice.upstream.Waiter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class DeviceLoginTokenlessTest {

    /** Replaces browser process creation entirely; false also exercises the manual-URL fallback. */
    private class RecordingBrowserOpener : BrowserOpener {
        val urls = mutableListOf<String>()

        override fun open(url: String): Boolean {
            urls.add(url)
            return false
        }
    }

    /** A loopback device-flow provider: a valid device authorization, then [tokenBody] on poll. */
    private fun serving(tokenBody: String, expiresIn: Long = 30, interval: Long = 0): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/device") { ex ->
            // interval 0 and a short expiry so the poll runs once and the deadline is never the
            // thing under test; the injected waiter makes the interval a no-op regardless.
            val body = """
                {"user_code":"ABCD-EFGH","device_code":"dev-code",
                 "verification_uri":"http://127.0.0.1:${server.address.port}/verify","verification_uri_complete":"",
                 "expires_in":$expiresIn,"interval":$interval}
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/token") { ex ->
            val body = tokenBody.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }

    private fun specFor(
        server: HttpServer,
        authPath: Path,
        account: OAuthLoginAccount? = null,
        afterPersist: DeviceLoginFinalizer = DeviceLoginFinalizer { _, _ -> },
    ): DeviceLoginSpec {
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
                // The permissive mapping the affected providers use: an absent token becomes "".
                toAuthJson = { body ->
                    val token = Regex(""""access_token"\s*:\s*"([^"]*)"""").find(body)?.groupValues?.get(1).orEmpty()
                    AuthJsonResult.Credential(buildJsonObject { put("access_token", JsonPrimitive(token)) })
                },
            ),
            authPath = authPath,
            account = account,
            afterPersist = afterPersist,
        )
    }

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
                    .run(specFor(server, authPath, account, afterPersist), waiter)
            }
            assertEquals(listOf("http://127.0.0.1:${server.address.port}/verify"), browser.urls)
            assertTrue(out.toString().contains("open the URL above to finish signing in"))
            ok to out.toString()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a device poll answering 200 with no token is not a sign-in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(serving("{}"), authPath)

        assertFalse(ok, "a token endpoint that issued nothing did not sign anyone in")
        assertFalse(Files.exists(authPath), "no credential file may be created: $printed")
        assertFalse(printed.contains("credentials written"), "nothing may be reported as written: $printed")
    }

    @Test
    fun `an aborted Kimi flow holds its ordinal while running then releases it`(@TempDir tmp: Path) = runBlocking {
        val primary = tmp.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val firstAccount = requireNotNull(LoginKimi().spec("kimi", primary, "auto").account)
        val server = serving("{}")
        val browser = RecordingBrowserOpener()
        val waiterEntered = CompletableDeferred<Unit>()
        val releaseWaiter = CompletableDeferred<Unit>()
        val running = async(Dispatchers.Default) {
            DeviceLoginFlow(TerminalOutput {}, browser).run(
                specFor(server, primary, firstAccount),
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

    @Test
    fun `a device poll answering 200 with a real token signs in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(serving("""{"access_token":"tok_device"}"""), authPath)

        assertTrue(ok, printed)
        assertTrue(Files.exists(authPath), "a real token must still be persisted: $printed")
        assertTrue(Files.readString(authPath).contains("tok_device"))
    }

    // DR-190 (DR-177's unenumerated fifth site): expires_in and interval come off the wire. A value that
    // does not fit in milliseconds wrapped `now + expiresInS * 1000` negative, so the poll never ran and
    // every attempt was EXPIRED before the first token request; the same product on the interval made
    // the wait negative. The deadline now degrades the way DR-177's credential expiry does.
    @Test
    fun `an expires_in past the millisecond range still polls and signs in`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(serving("""{"access_token":"tok_device"}""", expiresIn = Long.MAX_VALUE), authPath)

        assertTrue(ok, "an unrepresentable lifetime is not an instant expiry: $printed")
        assertTrue(Files.exists(authPath), printed)
    }

    @Test
    fun `an interval past the millisecond range waits a bounded, non-negative time`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val waits = mutableListOf<Long>()
        val (ok, printed) = runFlow(
            serving("""{"access_token":"tok_device"}""", interval = Long.MAX_VALUE),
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
            serving("""{"access_token":"tok_device"}"""),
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
            serving("{}"),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> ran += 1 },
        )
        assertFalse(ok, printed)
        assertEquals(0, ran, printed)
    }

    @Test
    fun `a throwing finalizer still yields SUCCESS`(@TempDir tmp: Path) {
        val authPath = tmp.resolve("auth.json")
        val (ok, printed) = runFlow(
            serving("""{"access_token":"tok_device"}"""),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> throw java.io.IOException("finalizer") },
        )
        assertTrue(ok, printed)
        assertTrue(Files.exists(authPath), printed)
        assertTrue(printed.contains("post-login step failed"), printed)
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
            serving("""{"access_token":"tok_device"}"""),
            authPath,
            afterPersist = DeviceLoginFinalizer { _, _ -> throw java.lang.IllegalStateException("mint exploded") },
        )
        assertTrue(ok, printed)
        assertTrue(Files.exists(authPath), printed)
        assertTrue(printed.contains("post-login step failed"), printed)
    }
}

// One hour, the cap DeviceLoginFlow applies to a wire interval before multiplying it into milliseconds.
private const val MAX_POLL_WAIT_MS = 3_600_000L
