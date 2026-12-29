// NEW: management addresses the requested command and rejects malformed requests before authentication starts.
package splice.accounts.claude

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.accounts.signin.LoginPrompt
import splice.accounts.signin.LoginState
import splice.accounts.signin.LoginStatus

private class TestNativePlaces : ClaudeLoginPlaces {
    val requested = mutableListOf<Pair<ClaudeLoginPlaceId, String?>>()
    val status = LoginStatus(
        "native-id",
        "claude-splice",
        LoginState.WAITING,
        prompt = LoginPrompt(browserUrl = "https://claude.ai/fixture", pasteBack = true),
    )

    override fun hasCarryingProof(head: String, session: String): Boolean = false

    override fun places(): List<ClaudeLoginPlaceView> = ClaudeLoginPlaceId.entries.map {
        ClaudeLoginPlaceView(
            it,
            "claude-splice",
            ClaudeLoginCredential("/synthetic/${it.wire}", false),
            ClaudeLoginIdentity(null),
            null,
            ClaudeLoginStanding(null, null),
        )
    }

    override suspend fun login(place: ClaudeLoginPlaceId, label: String?): LoginStatus {
        requested += place to label
        return status
    }

    override fun poll(id: String): LoginStatus? = status.takeIf { it.id == id }
    override suspend fun submit(id: String, code: String): Boolean = id == status.id && code == "synthetic-code"
    override fun carrying(head: String): ClaudeLoginPlaceId? =
        ClaudeLoginPlaceId.NATIVE.takeIf { head == "claude-splice" }
}

class ClaudeLoginRoutesTest {
    @Test
    fun `native routes target the command, reuse head polling, and refuse malformed labels before login`() =
        testApplication {
            val source = TestNativePlaces()
            val route = ClaudeLoginRoutes(ClaudeLoginPlacesSource { source })
            application {
                routing {
                    post("/api/claude-logins/{place}/login") { route.login(call) }
                    get("/api/auth/{head}/login/{id}") {
                        if (!route.poll(call)) call.respondText("unknown", status = HttpStatusCode.NotFound)
                    }
                    post("/api/auth/{head}/login/{id}/code") { route.submit(call) }
                }
            }
            val native = client.post("/api/claude-logins/claude/login") { setBody("""{"label":"named"}""") }
            assertEquals(HttpStatusCode.OK, native.status)
            assertEquals(listOf(ClaudeLoginPlaceId.NATIVE to "named"), source.requested)
            for (invalid in listOf("not-json", "[]", """{"label":7}""", """{"label":{}}""")) {
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/claude-logins/claude/login") { setBody(invalid) }.status,
                )
            }
            assertEquals(1, source.requested.size)
            val unknown = client.post("/api/claude-logins/wrong/login") { setBody("{}") }
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            val gone = client.post("/api/claude-logins/claude-splice/login") { setBody("{}") }
            assertEquals(HttpStatusCode.NotFound, gone.status, "the second login place no longer exists")
            val polled = client.get("/api/auth/claude-splice/login/native-id")
            assertEquals(HttpStatusCode.OK, polled.status)
            // the page draws the field for the code from this, on every card that shows the link
            assertTrue(polled.bodyAsText().contains("\"paste_code\":true"), polled.bodyAsText())
            assertEquals(HttpStatusCode.NotFound, client.get("/api/auth/other/login/native-id").status)
            for (invalid in listOf("""{"code":true}""", """{"code":7}""", "{}")) {
                val refused = client.post("/api/auth/claude-splice/login/native-id/code") { setBody(invalid) }
                assertEquals(HttpStatusCode.BadRequest, refused.status, invalid)
            }
            val code = client.post("/api/auth/claude-splice/login/native-id/code") {
                setBody("""{"code":"synthetic-code"}""")
            }
            assertEquals(HttpStatusCode.OK, code.status)
        }
}
