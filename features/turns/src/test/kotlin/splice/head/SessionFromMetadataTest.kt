package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.TurnPerf
import splice.core.version.ClientVersionTracker
import splice.head.turn.Materialized
import splice.head.turn.Preparation
import java.nio.file.Path

class SessionFromMetadataTest {
    // A stop finds a turn under the session it was placed in and marks the hash of its messages: a turn in no
    // session has neither.
    @Test
    fun `a request names its session in the body metadata, and the header stands in when the body does not`(
        @TempDir tmp: Path,
    ) = testApplication {
        val preparation = turnPreparation(tmp, ClientVersionTracker(testedVersion = "2.1.257"))
        val sessions = mutableMapOf<String, String?>()
        val hashes = mutableMapOf<String, String?>()
        application {
            routing {
                post("/v1/messages") {
                    val done = preparation.prepareTurn(call, TurnPerf()) as Materialized.Done<Preparation>
                    val ready = done.value as Preparation.Ready
                    val case = call.request.queryParameters["case"].orEmpty()
                    sessions[case] = ready.built.meta.scope.sessionId
                    hashes[case] = ready.messagesHash
                    call.respondText("ok")
                }
            }
        }

        suspend fun send(case: String, named: String?, userId: String?) {
            val response = client.post("/v1/messages?case=$case") {
                if (named != null) header("x-claude-code-session-id", named)
                header(HttpHeaders.ContentType, "application/json")
                setBody(streaming(userId))
            }
            assertEquals(HttpStatusCode.OK, response.status, case)
        }
        val inBody = """{"device_id":"d","account_uuid":"a","session_id":"s-body"}"""
        send("body", named = null, inBody)
        send("both", named = "s-header", inBody)
        send("header", named = "s-header", userId = null)
        send("neither", named = null, "not json")

        assertEquals(
            mapOf("body" to "s-body", "both" to "s-body", "header" to "s-header", "neither" to null),
            sessions,
            "the body names the session, the header stands in, and an unreadable user_id names none",
        )
        assertEquals(setOf("body", "both", "header"), hashes.filterValues { !it.isNullOrBlank() }.keys)
        assertNull(hashes["neither"], "no session: nothing for a stop to mark")
    }

    private fun streaming(userId: String?): String {
        val metadata = userId?.let { ""","metadata":{"user_id":${Json.encodeToString(it)}}""" }.orEmpty()
        return """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":16,""" +
            """"messages":[{"role":"user","content":"hello"}]$metadata}"""
    }
}
