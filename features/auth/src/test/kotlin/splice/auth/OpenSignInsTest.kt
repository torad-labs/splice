// A sign-in still open is one the console can find and end, however many others have run since. Driven through the
// console's own routes; the flow is a stand-in and no credential is written.
package splice.auth

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.signin.ConsoleAccountsSource
import splice.accounts.signin.HeadRestart
import splice.accounts.signin.LoginFailure
import splice.accounts.signin.LoginRoutes
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

private const val OPEN = "held"

// Past every sign-in the daemon remembers once it has finished.
private const val LATER_SIGN_INS = 300

class OpenSignInsTest {
    private val provider = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "https://example.invalid",
        auth = AuthConfig("custom-oauth"),
    )
    private val topology = Topology(
        heads = mapOf("team" to HeadConfig("login-test", 3099, "team--")),
        providers = mapOf("login-test" to provider),
    )
    private val flow = LoginFlow { attempt, _ ->
        if (attempt.label == OPEN) awaitCancellation()
        SignInResult.Failed(LoginFailure.NOT_COMPLETED)
    }
    private val accounts = ConsoleAccountsImpl(
        LoginSessions(flow = flow),
        topologies = ConsoleAccountsTopology { topology },
    )
    private val head = AccountHead(
        key = "team",
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(false, "custom-oauth", emptyMap())
        },
        restart = HeadRestart {},
    )

    private fun ApplicationTestBuilder.routes() {
        val logins = LoginRoutes(AccountHeadResolver { _, _ -> head }, ConsoleAccountsSource { accounts })
        application {
            routing {
                post("/api/auth/{head}/login") { logins.startLogin(call) }
                delete("/api/auth/{head}/login/{id}") { logins.cancelLogin(call) }
                get("/api/auth/logins") { logins.openLogins(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.start(label: String): String {
        val response = client.post("/api/auth/team/login") { setBody("""{"label":"$label"}""") }
        return json(response.bodyAsText()).text("id")
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.content

    @Test
    fun `an open sign-in is still listed and cancelled after hundreds of others`() = testApplication {
        routes()
        val open = start(OPEN)
        repeat(LATER_SIGN_INS) { val _ = start("other-$it") }

        val listed = json(client.get("/api/auth/logins").bodyAsText()).getValue("logins").jsonArray
        assertTrue(listed.any { it.jsonObject.text("id") == open }, "$open is not in $listed")

        val cancelled = client.delete("/api/auth/team/login/$open")
        val ended = cancelled.bodyAsText()
        assertEquals(HttpStatusCode.OK, cancelled.status, ended)
        assertEquals(LoginFailure.CANCELLED.wire, json(ended).text("failure_kind"))
    }
}
