// Whom an ID token must be for (docs/specs/server-mode.md, F2), as a laptop's trade meets it over the listener: the
// token's audience names this server's client, a token for several audiences names this client as the party it was
// issued to, and a token that names another party is refused whatever its audience.
package splice.server.signin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.ServerSignin
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

internal class IdTokenPartyTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val issuer = ClaimsIssuer()
    private val rig = ServerRig()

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
        val body = """{"code":"c","code_verifier":"v","redirect_uri":"$REDIRECT","nonce":"$SIGNIN_NONCE",""" +
            """"device":"d"}"""
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/signin/token"))
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertForAnotherClient(answer: HttpResponse<String>) {
        assertEquals(401, answer.statusCode(), answer.body())
        assertTrue("issued for another client" in answer.body(), answer.body())
    }

    private fun both(): JsonArray = JsonArray(listOf(JsonPrimitive(issuer.clientId), JsonPrimitive(OTHER_CLIENT)))

    @Test
    fun `a token for several audiences that names no party it was issued to is refused`() {
        issuer.audience = both()

        assertForAnotherClient(trade())
    }

    @Test
    fun `a token for this client alone that was issued to another party is refused`() {
        issuer.party = OTHER_CLIENT

        assertForAnotherClient(trade())
    }

    @Test
    fun `a token for several audiences that was issued to another party is refused`() {
        issuer.audience = both()
        issuer.party = OTHER_CLIENT

        assertForAnotherClient(trade())
    }

    @Test
    fun `a token for several audiences issued to this client signs its person in, as one for this client alone does`() {
        issuer.audience = both()
        issuer.party = issuer.clientId
        val several = trade()
        assertEquals(200, several.statusCode(), several.body())
        val minted = Json.parseToJsonElement(several.body()).jsonObject
        assertEquals(SIGNED_IN_EMAIL, minted.getValue("person").jsonPrimitive.content)

        issuer.audience = JsonPrimitive(issuer.clientId)
        issuer.party = null
        val alone = trade()
        assertEquals(200, alone.statusCode(), alone.body())
    }
}

private const val REDIRECT = "http://127.0.0.1:1/callback"
private const val OTHER_CLIENT = "another-app"
