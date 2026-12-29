// NEW: Dec 29, 2026 — Claude Code's own request for the person's next message runs under their session, but it is no
// reply of the chat: it never reaches the transcript. A follower that showed it kept a stray line and a chat that
// looked busy. Read off a real request, prepared as a head prepares it.
package splice.head.live

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.ForeignHostLog
import splice.core.failure.HeadVoice
import splice.core.memory.HeapBudget
import splice.core.perf.TurnPerf
import splice.head.AnthropicBodyParse
import splice.head.ClientAuth
import splice.head.RequestBodyReader
import splice.head.admission.AdmissionResponses
import splice.head.headDeps
import splice.head.turn.KIMI_MODEL
import splice.head.turn.Preparation
import splice.head.turn.TurnPreparation
import splice.head.turn.kimiTestProvider
import splice.head.turn.prepared
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path

private const val SESSION = "s1"
private const val SUGGESTION = "[SUGGESTION MODE: Suggest what the user might naturally type next.]"

class SuggestionStaysOffLiveTest {

    @TempDir
    lateinit var tmp: Path

    private val hub = LiveReplies(HeapBudget(heapLimitBytes = Long.MAX_VALUE, budgetBytes = Long.MAX_VALUE / 4))

    @Test
    fun `the request for the person's next message is no live reply`() {
        assertNull(hub.begin(request("""{"role":"user","content":[{"type":"text","text":"$SUGGESTION"}]}"""), "x"))
    }

    @Test
    fun `the person's own message after a suggestion is one`() {
        val history = """{"role":"user","content":"$SUGGESTION"},{"role":"assistant","content":"run it"}"""
        val reply = hub.begin(request("""$history,{"role":"user","content":"hello"}"""), "x")
        assertEquals(SESSION, reply?.facts?.session)
    }

    /** A streamed request with [messages], prepared by the preparation a head runs. */
    private fun request(messages: String): Preparation.Ready {
        val deps = headDeps(
            tmp = tmp,
            upstream = UpstreamClient(totalTimeoutMs = 1_000),
            gate = InflightGate({ 1 }),
        )
        val preparation = TurnPreparation(
            kimiTestProvider(),
            deps,
            RequestBodyReader(deps.policy.requestReadTimeoutMs),
            AnthropicBodyParse(),
            ClientAuth(
                deps,
                AdmissionResponses(HeadVoice("scripted", loginCommand = null)),
                ForeignHostLog("the test head", deps.log),
            ),
        )
        var ready: Preparation.Ready? = null
        testApplication {
            application {
                routing {
                    post("/v1/messages") {
                        ready = preparation.prepareTurn(call, TurnPerf()).prepared() as Preparation.Ready
                        call.respondText("ok")
                    }
                }
            }
            client.post("/v1/messages") {
                header(HttpHeaders.ContentType, "application/json")
                header("x-claude-code-session-id", SESSION)
                setBody("""{"model":"claude-kimi--$KIMI_MODEL","stream":true,"max_tokens":16,"messages":[$messages]}""")
            }
        }
        return requireNotNull(ready)
    }
}
