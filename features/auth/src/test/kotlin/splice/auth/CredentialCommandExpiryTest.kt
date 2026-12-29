// A provider's credential command says when its key ends. An expiry splice cannot read must not turn into a key that
// never ends, and a key that names none is used until the provider refuses it. Read over HTTP, as the login's card is.
package splice.auth

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.CommandCredential
import splice.upstream.codemode.ProcessDispatchers

private const val ENDS = "2030-01-02T03:04:05Z"

class CredentialCommandExpiryTest {
    /** What the login's card says of a provider whose credential command prints [json]. */
    private fun card(json: String): Map<String, String> {
        lateinit var said: Map<String, String>
        testApplication {
            val auth = CommandCredential(CredentialCommands(ProcessDispatchers().io()).of("echo '$json'"), log = {})
            application {
                routing {
                    get("/login") {
                        val _ = auth.renewNow()
                        call.respondText(Json.encodeToString(auth.describe().fields))
                    }
                }
            }
            said = Json.decodeFromString(client.get("/login").bodyAsText())
        }
        return said
    }

    @Test
    fun `an expiry that is no date gives no key`() {
        for (expiry in listOf("123", "true", "[]", "{}", "\"tomorrow\"")) {
            val said = card("""{"token":"synthetic-key","expires_at":$expiry}""")
            assertEquals(mapOf("state" to "failed", "error" to "printed no credential"), said, "expires_at: $expiry")
        }
    }

    @Test
    fun `a key names its end, or none`() {
        val dated = card("""{"token":"synthetic-key","expires_at":"$ENDS"}""")
        assertEquals(mapOf("state" to "held", "expires_at" to ENDS), dated)
        for (open in listOf("""{"token":"synthetic-key"}""", """{"token":"synthetic-key","expires_at":null}""")) {
            assertEquals(mapOf("state" to "held"), card(open), open)
        }
    }
}
