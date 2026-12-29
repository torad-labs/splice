// The dashboard path a browser sign-in returns to (docs/specs/server-mode.md, F2), as the listener's login route meets
// it: the path rides in a cookie, so it is held to its length as the cookie carries it, percent-encoded.
package splice.server.signin

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerForwardAuth
import splice.core.topology.ServerSignin
import splice.server.ServerRig
import splice.server.StandInIssuer
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class DashboardReturnPathTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val issuer = StandInIssuer()
    private val rig = ServerRig()

    @BeforeEach
    fun serve() {
        val signin = ServerSignin(issuer = issuer.url, clientId = issuer.clientId, domains = listOf("team.example"))
        val browser = ServerForwardAuth(allow = listOf("ada@team.example"), browserOrigin = "https://dash.example")
        val server = rig.config.copy(signin = signin, forwardAuth = browser)
        rig.open(state, emptyList(), server, signinSecret = issuer.clientSecret)
    }

    @AfterEach
    fun stop() {
        rig.close()
        issuer.close()
    }

    /** The status of a browser's start of a sign-in that is to return to [path]. */
    private fun login(path: String): Int {
        val asked = URLEncoder.encode(path, Charsets.UTF_8)
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$LOGIN?return_to=$asked"))
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode()
    }

    // 400 characters is well inside the 1,024 a path may be, but each of these is nine once percent-encoded: 3,601 in
    // the cookie, which with its other fields is past the 4 KiB a browser keeps for one.
    @Test
    fun `a return path that is short as typed and long as the cookie carries it is refused`() {
        assertEquals(400, login("/" + "報".repeat(400)))
    }

    @Test
    fun `a return path in another script that fits is taken, and the browser is sent to the provider`() {
        assertEquals(303, login("/報告/2026"))
    }
}

private const val LOGIN = "/server/forward-auth/login"
