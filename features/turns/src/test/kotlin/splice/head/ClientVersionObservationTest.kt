package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.GATEWAY_VERSION
import splice.core.perf.TurnPerf
import splice.core.version.ClientVersionTracker
import java.nio.file.Path

class ClientVersionObservationTest {
    @Test
    fun `message request observes Claude CLI user agent for its client session`(
        @TempDir tmp: Path,
    ) = testApplication {
        val versions = ClientVersionTracker(testedVersion = "2.1.257")
        val preparation = turnPreparation(tmp, versions)
        application {
            routing {
                post("/v1/messages") {
                    preparation.prepareTurn(call, TurnPerf())
                    call.respondText("ok")
                }
            }
        }

        client.post("/v1/messages") {
            header(HttpHeaders.UserAgent, "claude-cli/2.1.258 (external, cli)")
            header("x-claude-code-session-id", "session-new")
            header(HttpHeaders.ContentType, "application/json")
            setBody(REQUEST)
        }

        assertEquals(
            "Claude Code 2.1.258 is newer than the version splice $GATEWAY_VERSION was tested with (2.1.257)",
            versions.aggregateWarning(),
        )
    }
}

private const val REQUEST =
    """{"model":"claude-codex--gpt-5.6-sol","stream":false,"max_tokens":16,""" +
        """"messages":[{"role":"user","content":"hello"}]}"""
