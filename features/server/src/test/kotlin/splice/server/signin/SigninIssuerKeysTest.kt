// How the server follows the identity provider's signing keys and reads its answers (docs/specs/server-mode.md, F2),
// as a laptop's trade meets it over the listener: a key the provider replaced or withdrew stops being believed within
// the hour, and an answer too large to be an ID token is refused unread.
package splice.server.signin

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.ServerSignin
import splice.server.ServerRig
import splice.server.SetClock
import splice.server.StandInHead
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class SigninIssuerKeysTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val issuer = RotatingIssuer()
    private val clock = SetClock()
    private val rig = ServerRig(clock = clock)

    @BeforeEach
    fun serve() {
        val signin = ServerSignin(issuer.url, issuer.clientId, "SIGNIN_SECRET", listOf("team.example"))
        val server = rig.config.copy(signin = signin)
        rig.open(state, listOf(StandInHead(TestPorts.reserve())), server, signinSecret = "stand-in-client-secret")
    }

    @AfterEach
    fun stop() {
        rig.close()
        issuer.close()
    }

    /** A laptop's trade of a code for a key, with the ID token the issuer now answers. */
    private fun trade(): HttpResponse<String> {
        val body = """{"code":"c","code_verifier":"v","redirect_uri":"$REDIRECT","nonce":"$ROTATING_NONCE",""" +
            """"device":"d"}"""
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/signin/token"))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertSignsIn(answer: HttpResponse<String>) {
        assertEquals(200, answer.statusCode(), answer.body())
        assertTrue(ROTATING_EMAIL in answer.body(), answer.body())
    }

    @Test
    fun `key material the provider replaced under the same id is followed within the hour`() {
        assertSignsIn(trade())

        issuer.replaceKey()
        clock.pass(AN_HOUR_AND_A_SECOND)

        assertSignsIn(trade())
    }

    @Test
    fun `a key the provider withdrew is believed no longer than the hour`() {
        assertSignsIn(trade())

        issuer.withdrawKey()
        clock.pass(AN_HOUR_AND_A_SECOND)

        val answer = trade()
        assertEquals(401, answer.statusCode(), answer.body())
        assertTrue("a key the identity provider does not publish" in answer.body(), answer.body())
    }

    @Test
    fun `a token answer too large to be one is refused unread`() {
        issuer.padding = TWO_MEBIBYTES

        val answer = trade()

        assertEquals(401, answer.statusCode(), answer.body())
        assertTrue("larger than" in answer.body(), answer.body())
    }

    @Test
    fun `a refusal of any size says only the provider's status`() {
        issuer.padding = TWO_MEBIBYTES
        issuer.tokenStatus = 500

        val answer = trade()

        assertEquals(401, answer.statusCode(), answer.body())
        assertTrue("the identity provider refused the code (HTTP 500)" in answer.body(), answer.body())
    }
}

private const val REDIRECT = "http://127.0.0.1:1/callback"
private const val AN_HOUR_AND_A_SECOND = 3_601L
private const val TWO_MEBIBYTES = 2 * 1024 * 1024
