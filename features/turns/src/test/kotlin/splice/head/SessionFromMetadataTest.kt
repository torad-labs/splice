package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.TurnPerf
import splice.core.version.ClientVersionTracker
import splice.head.turn.Materialized
import splice.head.turn.Preparation
import java.nio.file.Path

class SessionFromMetadataTest {
    // A streaming turn with a session is the one a stop can mark (messagesHash), so a hash is the visible proof the
    // request was placed in a session: here the only place the session is named is the body's metadata.user_id.
    @Test
    fun `a request names its session in the body metadata, and the header stands in when the body does not`(
        @TempDir tmp: Path,
    ) = testApplication {
        val preparation = turnPreparation(tmp, ClientVersionTracker(testedVersion = "2.1.257"))
        val hashes = mutableMapOf<String, String?>()
        application {
            routing {
                post("/v1/messages") {
                    val done = preparation.prepareTurn(call, TurnPerf()) as Materialized.Done<Preparation>
                    val ready = done.value as Preparation.Ready
                    hashes[call.request.queryParameters["case"].orEmpty()] = ready.messagesHash
                    call.respondText("ok")
                }
            }
        }

        client.post("/v1/messages?case=body") {
            header(HttpHeaders.ContentType, "application/json")
            setBody(streaming("""{"device_id":"d","account_uuid":"a","session_id":"s-body"}"""))
        }
        client.post("/v1/messages?case=header") {
            header("x-claude-code-session-id", "s-header")
            header(HttpHeaders.ContentType, "application/json")
            setBody(streaming(null))
        }
        client.post("/v1/messages?case=neither") {
            header(HttpHeaders.ContentType, "application/json")
            setBody(streaming("not json"))
        }

        assertNotNull(hashes["body"], "the body's metadata names the session")
        assertNotNull(hashes["header"], "no metadata: the header names it")
        assertNull(hashes["neither"], "an unreadable user_id and no header: no session")
    }

    private fun streaming(userId: String?): String {
        val metadata = userId?.let { ""","metadata":{"user_id":${Json.encodeToString(it)}}""" }.orEmpty()
        return """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":16,""" +
            """"messages":[{"role":"user","content":"hello"}]$metadata}"""
    }
}
