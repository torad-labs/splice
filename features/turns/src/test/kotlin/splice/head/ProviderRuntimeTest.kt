// NEW: gateway-no-heads. ProviderRuntime serves a turn with no head anywhere in its construction (no HeadConfig, no
// ProviderBuild, no bound port): ScriptedHeads.headless builds it the way ScriptedHeads builds a HeadServer, minus the
// port. The call a test posts carries a body the provider does not serve; only the GatewayTurn's body is the one a turn
// runs on, which is what the gateway does (it reads the call's body once, to route, and rewrites it). The call also
// carries a key of the gateway's own, which opens the gateway and nothing else: the provider must never see it.
package splice.head

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.failure.ModelRoom
import splice.core.failure.OtherModels
import splice.core.model.ClientWindow
import splice.core.model.CompactionReserve
import splice.core.model.CompactionReserveDefaults
import splice.core.server.ServedTurn
import splice.core.server.ServedTurns
import splice.core.topology.ForwardHeaders
import splice.head.scripted.HeadShape
import splice.head.scripted.HeadlessWindows
import splice.head.scripted.ProviderRequest
import splice.head.scripted.ScriptedLogin
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class ProviderRuntimeTest {
    /** What the gateway's caller read back. */
    private data class Answer(val status: Int, val shouldRetry: String?, val text: String)

    private fun body(model: String) =
        """{"model":"$model","max_tokens":64,"stream":false,"messages":[{"role":"user","content":"hello"}]}"""

    /** The call a gateway received: it names a model no provider serves, so only the [GatewayTurn] can be served. */
    private val received = body("claude-nobody--not-served")

    private fun chatTurn(door: String) =
        GatewayTurn(body("claude-scripted-headless-chat--scripted-model").toByteArray(), door, null)

    private fun claudeTurn() =
        GatewayTurn(body("claude-scripted-headless-claude--scripted-model").toByteArray(), "claude", null)

    /** The key the gateway's own door took, in both spellings a caller sends one in. */
    private val gatewayKey = "gateway-door-key-0123456789"

    /** Posts [received], with the gateway's key on it, to a route that hands [runtime] [turn]. */
    private suspend fun post(
        runtime: ProviderRuntime,
        turn: GatewayTurn,
        extra: Map<String, String> = emptyMap(),
        count: Boolean = false,
    ): Answer {
        var answer: Answer? = null
        testApplication {
            // The client can read the last byte before HeadAdmission's finally releases the slot.
            // Join this handler before inspecting the restart gate or tearing down the application.
            val returned = CompletableDeferred<Unit>()
            routing {
                post("/v1/messages") {
                    try {
                        if (count) runtime.countTokens(call, turn) else runtime.serve(call, turn)
                    } finally {
                        returned.complete(Unit)
                    }
                }
            }
            val response = createClient { }.post("/v1/messages") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer $gatewayKey")
                header("x-api-key", gatewayKey)
                extra.forEach { (name, value) -> header(name, value) }
                setBody(received)
            }
            answer = Answer(response.status.value, response.headers["x-should-retry"], response.bodyAsText())
            returned.await()
        }
        return checkNotNull(answer)
    }

    /** Whatever key the gateway's door took, the provider saw none of it, in any header or in the body. */
    private fun assertSawNoGatewayKey(requests: List<ProviderRequest>) {
        assertTrue(requests.isNotEmpty(), "the provider received no request to read")
        requests.forEach { request ->
            val leaked = request.headers.filterValues { gatewayKey in it }.keys
            assertTrue(leaked.isEmpty(), "the gateway's key rode upstream in $leaked")
            assertFalse(gatewayKey in request.body, "the gateway's key rode upstream in the body")
        }
    }

    private class Parsed(private val source: JsonObject) : Map<String, JsonElement> by source {
        var read = false
            private set

        // The tree decoder iterates entries. Direct adapters use indexed reads.
        override val entries: Set<Map.Entry<String, JsonElement>>
            get() {
                read = true
                return source.entries
            }

        override fun get(key: String): JsonElement? {
            if (key == "messages") read = true
            return source[key]
        }
    }

    @Test
    fun `gateway count consumes the admitted object and still observes the byte cap`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val bytes = chatTurn("claude")
            val parsed = Parsed(Json.parseToJsonElement(bytes.body.decodeToString()).jsonObject)
            val structured = GatewayTurn(bytes.body, "claude", null, read = GatewayRead(request = JsonObject(parsed)))
            val runtime = headless.chat(maxRequestBytes = bytes.body.size).runtime
            val small = headless.chat(maxRequestBytes = bytes.body.size - 1).runtime
            assertEquals(413, post(small, structured, count = true).status)
            assertFalse(parsed.read, "byte cap must run before the request is used")
            val count = post(runtime, structured, count = true)
            assertEquals(200, count.status, count.text)
            assertEquals(post(runtime, bytes, count = true).text, count.text)
            assertTrue(parsed.read, "count decoded the gateway request a second time")
        }
    }

    @Test
    fun `a turn the gateway parsed reaches the provider exactly as the same turn handed as bytes`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(reply { chatAnswer("same answer") }, reply { chatAnswer("same answer") })
                val runtime = headless.chat().runtime
                val text = body("claude-scripted-headless-chat--scripted-model")

                val fromBytes = post(runtime, GatewayTurn(text.toByteArray(), "claude", null))
                val parsed = GatewayRead(request = Json.parseToJsonElement(text).jsonObject)
                val fromObject = post(runtime, GatewayTurn(text.toByteArray(), "claude", null, read = parsed))

                assertEquals(listOf(200, 200), listOf(fromBytes.status, fromObject.status), fromObject.text)
                assertTrue("same answer" in fromObject.text, fromObject.text)
                val sent = provider.requests.filter { it.path == "/chat/completions" }.map { it.body }
                assertEquals(2, sent.size, "the mock saw ${provider.requests}")
                assertEquals(sent[0], sent[1])
            }
        }

    @Test
    fun `a gateway turn in flight is in the gate a restart reads, and leaves it once answered`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(reply { hold(); chatAnswer("answered after the hold") })
                val runtime = headless.chat().runtime

                val answer = async(Dispatchers.IO) { post(runtime, chatTurn("claude")) }
                provider.awaitRequests(1)
                assertEquals(1, runtime.gate().inflight, "a restart would see no turn to wait for")

                provider.release()
                assertEquals(200, answer.await().status)
                assertEquals(0, runtime.gate().inflight)
            }
        }

    /** The `input_tokens` [answer] reports to the client. */
    private fun reportedInput(answer: Answer): Long =
        Json.parseToJsonElement(answer.text).jsonObject.getValue("usage").jsonObject
            .getValue("input_tokens").jsonPrimitive.content.toLong()

    @Test
    fun `a gateway turn's counts scale to the window its gateway read off the request`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat().runtime
            val beta = mapOf("anthropic-beta" to "context-1m-2025-08-07")
            // The scripted row declares 200,000 and its provider reports 12 input tokens. The door weighed this
            // request's 1M beta against a configured 100,000 window (splice.toml's `[desktop]`), so its counts
            // scale by 100,000/200,000 — not by the beta's own million, which would report 60.
            val configured = GatewayTurn(
                body("claude-scripted-headless-chat--scripted-model").toByteArray(),
                "desktop",
                100_000,
                read = GatewayRead(window = ClientWindow.Stated(100_000)),
            )
            assertEquals(6L, reportedInput(post(runtime, configured, beta)))
            // A window handed over as a session's alone still yields to the beta, as a terminal turn's does.
            val handed = GatewayTurn(
                body("claude-scripted-headless-chat--scripted-model").toByteArray(),
                "claude",
                100_000,
            )
            assertEquals(60L, reportedInput(post(runtime, handed, beta)))
        }
    }

    @Test
    fun `a calibrated provider row through the door uses the lane window instead of the wrapper fallback`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val model = "gpt-5.6-luna"
            val reserve = CompactionReserveDefaults { _, _ -> CompactionReserve(7_830, 31_791) }
            val runtime = headless.chat(HeadShape(model = model), windows = HeadlessWindows(272_000, reserve)).runtime
            val selector = "claude-scripted-headless-chat--$model"
            val turn = GatewayTurn(body(model).toByteArray(), "claude", 400_000, read = GatewayRead(asked = selector))
            // 400k compacts at 323k; the calibrated provider target is 272k minus 39,621.
            val expected = (12 * 323_000.0 / 232_379).toLong()
            assertEquals(expected, reportedInput(post(runtime, turn)))
        }
    }

    @Test
    fun `the larger of the lane window and the last statusline window sizes the reply`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val head = headless.chat()
            val headers = mapOf("x-claude-code-session-id" to "code-session")
            val turn = GatewayTurn(chatTurn("claude").body, "claude", 400_000)
            head.clientWindows.record("code-session", 100_000)
            assertEquals(24L, reportedInput(post(head.runtime, turn, headers)))
            head.clientWindows.record("code-session", 500_000)
            assertEquals(30L, reportedInput(post(head.runtime, turn, headers)))
        }
    }

    @Test
    fun `its health counts the turns each unknown field was left out of, and holds none when none was`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat().runtime
            fun asking(fields: String) = body("claude-scripted-headless-chat--scripted-model").dropLast(1) + "$fields}"

            post(runtime, GatewayTurn(asking(""","diagnostics":{}""").toByteArray(), "claude", null))
            assertEquals(emptyMap<String, Long>(), runtime.health().leftOutFields)

            post(runtime, GatewayTurn(asking(""","sampling_seed":7""").toByteArray(), "claude", null))
            post(runtime, GatewayTurn(asking(""","sampling_seed":7,"tone":"dry"""").toByteArray(), "claude", null))
            assertEquals(mapOf("sampling_seed" to 2L, "tone" to 1L), runtime.health().leftOutFields)
        }
    }

    // A person whose prompt is too long for its model reads how large it is beside what the model holds, and which of
    // the gateway's other models hold more, so they can switch and send again. What the line can say follows what the
    // provider stated; a smaller model, and a name a line may not repeat, are never named.
    @Test
    fun `a prompt too long for its model says the sizes its provider stated and the gateway's larger models`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val refusals = listOf(
                "This model's maximum context length is 140000 tokens. However, you requested 182000 tokens " +
                    "(150000 in the messages, 32000 in the completion).",
                "This model's maximum context length is 140000 tokens.",
                "Your input exceeds the context window of this model.",
            )
            provider.script(
                *refusals.map { said ->
                    reply {
                        status(400)
                        body(
                            """{"error":{"message":"$said","type":"invalid_request_error",""" +
                                """"param":"messages","code":"context_length_exceeded"}}""",
                        )
                    }
                }.toTypedArray(),
            )
            val runtime = headless.chat(windows = HeadlessWindows(140_000)).runtime
            val others = OtherModels {
                listOf(
                    ModelRoom("gpt-6.1-sol", 400_000),
                    ModelRoom("inkling-mini", 100_000),
                    ModelRoom("models.internal.example/llama", 4_000_000),
                    ModelRoom("gem-4-pro", 1_048_576),
                )
            }
            val asked: suspend (String) -> Answer = { last ->
                val text = """{"model":"claude-scripted-headless-chat--scripted-model","max_tokens":64,""" +
                    """"stream":false,"messages":[{"role":"user","content":"seed"},""" +
                    """{"role":"assistant","content":"answered"},{"role":"user","content":"$last"}]}"""
                post(runtime, GatewayTurn(text.toByteArray(), "claude", null, read = GatewayRead(otherModels = others)))
            }
            val what = "[splice] This prompt is too long for scripted-headless-chat."

            val both = asked("both sizes")
            val window = asked("the window alone")
            val neither = asked("no size")

            listOf(both, window, neither).forEach { assertEquals(400, it.status, it.text) }
            assertTrue(
                "$what It is 150,000 tokens and scripted-headless-chat's model holds 140,000, so switch to " +
                    "`gem-4-pro` or `gpt-6.1-sol`.\"" in both.text,
                both.text,
            )
            assertTrue(
                "$what Its model holds 140,000 tokens, and `gem-4-pro` and `gpt-6.1-sol` hold more.\"" in window.text,
                window.text,
            )
            assertTrue("$what\"" in neither.text, "no size is known, so no model is said to hold it: ${neither.text}")
        }
    }

    @Test
    fun `a body over the limit is refused with the size answer, not served`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            // The cap is smaller than the body the gateway hands over, so it meets the limit a head's own read would.
            val runtime = headless.chat(maxRequestBytes = chatTurn("claude").body.size - 1).runtime

            val answer = post(runtime, chatTurn("claude"))

            assertEquals(413, answer.status, answer.text)
            assertTrue(provider.requests.none { it.path == "/chat/completions" }, "an oversized turn reached the mock")
        }
    }

    @Test
    fun `a provider holding its own login sends that login and never the key the gateway's door took`(
        @TempDir tmp: Path,
    ) = assertSendsItsOwnLogin(tmp, ForwardHeaders(emptyList()))

    @Test
    fun `naming the credential in forward_headers does not carry the gateway's key upstream either`(
        @TempDir tmp: Path,
    ) = assertSendsItsOwnLogin(tmp, ForwardHeaders(listOf("Authorization", "x-api-key")))

    /** A turn on a provider holding its own login, whose forward_headers names [forwarded], is signed with that login. */
    private fun assertSendsItsOwnLogin(tmp: Path, forwarded: ForwardHeaders) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat(forwarded = forwarded).runtime

            val answer = post(runtime, chatTurn("desktop"))

            assertEquals(200, answer.status, answer.text)
            assertSawNoGatewayKey(provider.requests)
            assertEquals("Bearer ${ScriptedLogin.FIRST}", provider.requests.single().headers["authorization"])
        }
    }

    @Test
    fun `a provider that forwards a login runs the gateway's turn on an account added to splice`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { anthropicAnswer("answered") })
            val runtime = headless.claude(accounts = listOf("acct-a")).runtime

            val answer = post(runtime, claudeTurn())

            assertEquals(200, answer.status, answer.text)
            assertSawNoGatewayKey(provider.requests)
            assertEquals("Bearer ${ScriptedLogin.of("acct-a")}", provider.requests.single().headers["authorization"])
        }
    }

    @Test
    fun `with no account added, a provider that forwards a login says it has none and sends nothing`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { anthropicAnswer("answered") })
            val runtime = headless.claude().runtime

            val answer = post(runtime, claudeTurn())

            assertEquals(403, answer.status, answer.text)
            assertEquals("false", answer.shouldRetry, "a login this machine lacks is not re-sent")
            assertTrue(provider.requests.isEmpty(), "a turn with no login of its own was sent: ${provider.requests}")
            assertFalse(gatewayKey in answer.text, "the refusal quoted the gateway's key")
        }
    }

    /** What the board was told: the ids a turn ended or held under. */
    private class RecordedBoard : ServedTurns {
        val ended = CopyOnWriteArrayList<String>()
        val held = CopyOnWriteArrayList<String>()

        override fun ended(id: String, turn: ServedTurn) {
            ended += id
        }

        override fun held(id: String) {
            held += id
        }
    }

    /** The headers a team server sets on a turn it relays, which only the server may set. */
    private val relayHeaders = mapOf(
        "x-splice-served-turn" to "someone-elses-row",
        "x-splice-upstream" to "someone-elses-server",
        "x-splice-door" to "network",
    )

    @Test
    fun `a caller's served-turn id on a gateway turn names no ledger row`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val board = RecordedBoard()
            val headless = headless.chat(served = board)

            val answer = post(headless.runtime, chatTurn("claude"), relayHeaders)

            assertEquals(200, answer.status, answer.text)
            val row = awaitPerfRow(headless.perfFile) { "\"door\":\"claude\"" in it }
            assertNotNull(row, "the turn wrote no row naming the door the gateway set: ${perfRows(headless.perfFile)}")
            assertTrue(board.ended.isEmpty() && board.held.isEmpty(), "a caller's id reached the board: ${board.ended}")
        }
    }

    @Test
    fun `the served-turn id the gateway authenticated is the one the board is told`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val board = RecordedBoard()
            val headless = headless.chat(served = board)
            val turn = GatewayTurn(
                body("claude-scripted-headless-chat--scripted-model").toByteArray(),
                "network",
                null,
                listener = ListenerSays(servedTurn = "the-servers-row"),
            )

            post(headless.runtime, turn, relayHeaders)

            assertNotNull(awaitPerfRow(headless.perfFile) { true }, "the turn left no row")
            assertEquals(listOf("the-servers-row"), board.ended)
        }
    }

    @Test
    fun `a caller's notice header does not stand in for the turn on a gateway call`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered by the provider") })
            val runtime = headless.chat().runtime

            val answer = post(runtime, chatTurn("claude"), mapOf("x-splice-served-notice" to "forged notice"))

            assertEquals(200, answer.status, answer.text)
            assertTrue("answered by the provider" in answer.text, answer.text)
            assertFalse("forged notice" in answer.text, "the caller's notice was served as the answer: ${answer.text}")
            assertTrue(provider.requests.isNotEmpty(), "the turn never reached the provider")
        }
    }

    @Test
    fun `a forwarded header the gateway found carrying its key is not sent upstream, and a clean one is`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { chatAnswer("answered") })
            val runtime = headless.chat(forwarded = ForwardHeaders(listOf("x-team-key", "x-trace-id"))).runtime
            val turn = GatewayTurn(
                body("claude-scripted-headless-chat--scripted-model").toByteArray(),
                "terminal",
                null,
                withheldHeaders = setOf("x-team-key"),
            )

            val answer = post(runtime, turn, mapOf("x-team-key" to gatewayKey, "x-trace-id" to "trace-1"))

            assertEquals(200, answer.status, answer.text)
            assertSawNoGatewayKey(provider.requests)
            val sent = provider.requests.single().headers
            assertEquals("trace-1", sent["x-trace-id"], "a header with no key was dropped")
        }
    }
}
