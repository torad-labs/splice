// NEW: Dec 29, 2026 — Claude Code's own request for what the person might say next runs under their session, and its
// answer is a suggestion, not a reply: a follower is told which it is. Read off a real request, prepared as a head
// prepares it.
package splice.head.live

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

class SuggestionMarkedLiveTest {

    @TempDir
    lateinit var tmp: Path

    private val hub = LiveReplies(HeapBudget(heapLimitBytes = Long.MAX_VALUE, budgetBytes = Long.MAX_VALUE / 4))

    @Test
    fun `a suggestion is told apart from a reply and stands for who joins later, until the session's next turn`() {
        val asking = """{"role":"user","content":[{"type":"text","text":"$SUGGESTION"}]}"""
        val suggested = answered(asking, "run the tests")
        val late = events()
        assertEquals(listOf("hello", "turn", "text", "end"), late.map { it.first })
        assertEquals("true", late[1].second["suggestion"].toString())
        assertEquals("\"run the tests\"", late[2].second["delta"].toString())
        assertEquals("[]", late[0].second["live"].toString(), "it is no turn in flight")
        assertEquals(suggested.id, late[1].second["turn"]?.jsonPrimitive?.content)

        val history = """$asking,{"role":"assistant","content":"run it"}"""
        val own = answered("""$history,{"role":"user","content":"hello"}""", "On it.")
        assertFalse(own.facts.suggestion, "an earlier request for a suggestion is history")
        assertEquals(listOf("hello"), events().map { it.first })
    }

    /** The turn of [messages], answered with [text] while nobody follows, and over. */
    private fun answered(messages: String, text: String): LiveReply {
        val reply = requireNotNull(hub.begin(request(messages), "x"))
        reply.frame(frame("message_start", """"message":{"id":"msg","content":[]}"""))
        reply.frame(frame("content_block_start", """"index":0,"content_block":{"type":"text","text":""}"""))
        reply.frame(frame("content_block_delta", """"index":0,"delta":{"type":"text_delta","text":"$text"}"""))
        reply.frame("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
        reply.close(errorFollows = false)
        reply.settle()
        return reply
    }

    private fun frame(type: String, fields: String) = "event: $type\ndata: {\"type\":\"$type\",$fields}\n\n"

    /** What someone who follows the session now is sent at once. */
    private fun events(): List<Pair<String, JsonObject>> {
        val follow = hub.follow(SESSION) {}
        val sent = listOf(follow.hello) + generateSequence { follow.events.tryReceive().getOrNull() }
        follow.leave()
        return sent.map { event ->
            val (name, data) = event.trim().lines()
            name.removePrefix("event: ") to Json.parseToJsonElement(data.removePrefix("data: ")).jsonObject
        }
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
