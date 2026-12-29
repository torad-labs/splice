// Sign-ins that meet something out of the ordinary: a provider's extreme poll interval, a code that runs out between
// two polls, a credential file or a pool file that is not what it should be, a sign-in that cannot be built.
package splice.oauth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.topology.AuthKind
import splice.core.util.JsonScalars
import splice.upstream.Waiter
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path

private const val HOUR_MS = 3_600_000L

// A real wait never comes back early, and the wall clock may read a hair behind the timer.
private const val LATE_MS = 50L
private const val SIGNED_IN = """{"access_token":"tok","account":"them"}"""

class SignInOddInputsTest {
    @TempDir
    lateinit var dir: Path

    private val authPath: Path get() = dir.resolve("auth.json")

    private val credential = AuthJsonFromResponse { AuthJsonResult.Credential(Json.parseToJsonElement(it).jsonObject) }

    /** A provider whose device code lives [expiresInS] and whose token endpoint says slow_down [slowDowns] times
     *  before it signs the person in. */
    private fun deviceSignIn(expiresInS: Long, intervalS: Long, slowDowns: Int, waiter: Waiter): Boolean {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var polls = 0
        server.createContext("/device") { ex ->
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.createContext("/token") { ex ->
            val pending = polls++ < slowDowns
            val bytes = (if (pending) """{"error":"slow_down"}""" else SIGNED_IN).toByteArray()
            ex.sendResponseHeaders(if (pending) 400 else 200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val code = DeviceAuthorization("ABCD", "device", "$base/verify", "", expiresInS, intervalS)
        val spec = DeviceLoginSpec(
            head = "probe",
            client = DeviceClient("client", emptyMap()),
            deviceAuth = DeviceAuthEndpoint("$base/device", { "client_id=$it" }, { code }),
            tokenEndpoint = DeviceTokenEndpoint("$base/token", { device, _ -> "device_code=$device" }, credential),
            authPath = authPath,
        )
        return try {
            runBlocking { DeviceLoginFlow(TerminalOutput {}).run(spec, waiter, LoginObserver {}) }
        } finally {
            server.stop(0)
        }
    }

    private fun browserSpec(server: TokenServer, account: OAuthLoginAccount? = null) = LoginSpec(
        head = "probe",
        authorizeUrl = "http://127.0.0.1/unused",
        callback = LoopbackCallback(port = 0, path = "/cb", expectedState = "s"),
        exchange = TokenExchange(server.url, { code -> "code=$code" }, credential),
        authPath = authPath,
        account = account,
    )

    @Test
    fun `an absurd poll interval stays an hour however often the provider says to slow down`() {
        val waits = mutableListOf<Long>()

        val signedIn = deviceSignIn(expiresInS = 14_400, intervalS = Long.MAX_VALUE, slowDowns = 2) { waits += it }

        assertTrue(signedIn)
        assertEquals(listOf(HOUR_MS, HOUR_MS, HOUR_MS), waits)
    }

    @Test
    fun `a code that runs out before the next poll is not sent`() {
        val signedIn = deviceSignIn(expiresInS = 1, intervalS = 2, slowDowns = 0) { delay(it + LATE_MS) }

        assertFalse(signedIn, "the provider would still have taken the code, but its lifetime was over")
        assertFalse(Files.exists(authPath))
    }

    @Test
    fun `a credential file that holds no object is named before the sign-in replaces it`() {
        Files.writeString(authPath, "[]")
        val out = StringBuilder()

        val signedIn = TokenServer(SIGNED_IN).use { server ->
            val flow = OAuthLoginFlow(TerminalOutput { out.appendLine(it) })
            runBlocking { flow.exchangeAndPersist(browserSpec(server), "c") }
        }

        assertTrue(signedIn)
        assertTrue("the sign-in replaces it whole" in out, out.toString())
        val written = Json.parseToJsonElement(Files.readString(authPath)).jsonObject
        assertEquals("tok", JsonScalars.str(written, "access_token"))
    }

    @Test
    fun `a pool file no account can be named after does not refuse a new login`() {
        val kind = AuthKind.ChatgptOAuth
        val files = OAuthAccountFiles()
        Files.writeString(authPath, """{"access_token":"mine","account":"me"}""")
        val pool = Files.createDirectories(files.poolDir(kind, authPath))
        Files.writeString(
            pool.resolve("primary.json"),
            """{"splice_auth_kind":"${kind.wire}","splice_account_label":"primary","account":"them"}""",
        )
        val account = files.loginAccount(
            kind,
            authPath,
            "auto",
            defaultLabel = { json -> json?.let { "plus-them" } },
            identity = { JsonScalars.str(it, "account") },
        )

        val signedIn = TokenServer(SIGNED_IN).use { server ->
            runBlocking { OAuthLoginFlow(TerminalOutput {}).exchangeAndPersist(browserSpec(server, account), "c") }
        }

        assertTrue(signedIn, account.refusal())
        assertTrue(Files.exists(pool.resolve("plus-them.json")))
    }

    @Test
    fun `a sign-in that cannot be built gives its port back`() {
        val port = TestPorts.reserve()

        assertThrows<IllegalStateException> {
            runBlocking { OAuthLoginFlow(TerminalOutput {}).code(port) { error("no sign-in for this port") } }
        }

        assertThrows<ConnectException> { Socket("127.0.0.1", port).close() }
    }
}
