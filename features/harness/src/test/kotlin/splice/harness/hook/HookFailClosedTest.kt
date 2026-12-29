package splice.harness.hook

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.harness.agent.AgentSession
import splice.harness.capabilities.WorkerKeys
import splice.harness.capabilities.WorkerMcpServers
import splice.harness.workers.HttpWorker
import splice.harness.workers.McpWorker
import splice.upstream.LifecycleScope
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class HookFailClosedTest {
    private val session = AgentSession(
        id = "s-hook",
        folder = null,
        head = "codex",
        model = "gpt-test",
        caller = "door",
    )

    private fun runs(logs: MutableList<String>): HookRuns {
        val client = HttpClient.newHttpClient()
        return HookRuns(
            head = "codex",
            port = NoModeHooks,
            http = HttpWorker(client, Dispatchers.IO, WorkerKeys { null }),
            mcp = McpWorker(WorkerMcpServers { _, _ -> emptyMap() }, client, Dispatchers.IO),
            scope = LifecycleScope(Dispatchers.IO),
            log = LogSink { logs += it },
        )
    }

    private fun withHttpWorker(resultText: String, block: suspend (String) -> Unit) = runBlocking {
        val line = JsonWire.string(
            buildJsonObject {
                put("type", "result")
                put("text", resultText)
            },
        ) + "\n"
        val bytes = line.toByteArray(StandardCharsets.UTF_8)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hook") { exchange ->
                exchange.requestBody.readAllBytes()
                exchange.responseHeaders.add("Content-Type", "application/x-ndjson")
                exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            block("http://127.0.0.1:${server.address.port}/hook")
        } finally {
            server.stop(0)
        }
    }

    private fun httpSpec(url: String, moment: HookMoment, failClosed: Boolean): HookSpec = HookSpec(
        mode = "guard",
        moment = moment,
        order = 0,
        timeoutMs = TIMEOUT_MS,
        failClosed = failClosed,
        worker = HookWorker.Http(url, authEnv = null),
    )

    @Test
    fun `explicit pass answer passes even when failClosed is true`() {
        withHttpWorker("""{"answer":"pass"}""") { url ->
            val logs = mutableListOf<String>()
            val answer = runs(logs).one(
                httpSpec(url, HookMoment.REQUEST, failClosed = true),
                HookMoment.REQUEST,
                session,
                JsonObject(emptyMap()),
            )
            assertEquals(HookAnswer.Pass, answer)
            assertTrue(logs.isEmpty(), logs.joinToString())
        }
    }

    @Test
    fun `malformed JSON, unknown answers, and rewrite without object body obey failClosed`() {
        val invalidReplies = listOf(
            "not json at all",
            "{unterminated",
            "{answer: pass}",
            """["pass"]""",
            "42",
            "{}",
            """{"answer":true}""",
            """{"answer":""}""",
            """{"answer":"allow"}""",
            """{"answer":"rewrite"}""",
            """{"answer":"rewrite","body":"not-an-object"}""",
            """{"answer":"rewrite","body":null}""",
            """{"answer":"rewrite","body":[1,2]}""",
        )
        invalidReplies.forEach { reply ->
            withHttpWorker(reply) { url ->
                val closedLogs = mutableListOf<String>()
                val closed = runs(closedLogs).one(
                    httpSpec(url, HookMoment.REQUEST, failClosed = true),
                    HookMoment.REQUEST,
                    session,
                    JsonObject(emptyMap()),
                )
                assertTrue(
                    closed is HookAnswer.Refuse && "guard could not run its request hook" in closed.reason,
                    "failClosed=true must refuse invalid reply `$reply`, got $closed",
                )

                val openLogs = mutableListOf<String>()
                val open = runs(openLogs).one(
                    httpSpec(url, HookMoment.REQUEST, failClosed = false),
                    HookMoment.REQUEST,
                    session,
                    JsonObject(emptyMap()),
                )
                assertEquals(HookAnswer.Pass, open, "failClosed=false must pass invalid reply `$reply`")
                assertTrue(openLogs.isNotEmpty(), "failClosed=false must log invalid reply `$reply`")
            }
        }
    }

    @Test
    fun `an answer without the text or model it needs obeys failClosed`() {
        val incomplete = listOf(
            HookMoment.ON_STOP to """{"answer":"replace"}""",
            HookMoment.ON_STOP to """{"answer":"replace","text":null}""",
            HookMoment.ON_STOP to """{"answer":"continue"}""",
            HookMoment.SESSION_START to """{"answer":"context"}""",
            HookMoment.SESSION_START to """{"answer":"model"}""",
            HookMoment.SESSION_START to """{"answer":"model","model":" "}""",
        )
        incomplete.forEach { (moment, reply) ->
            withHttpWorker(reply) { url ->
                val closed = runs(mutableListOf())
                    .one(httpSpec(url, moment, failClosed = true), moment, session, JsonObject(emptyMap()))
                assertTrue(closed is HookAnswer.Refuse && "without its" in closed.reason, "`$reply` answered $closed")
                val open = runs(mutableListOf())
                    .one(httpSpec(url, moment, failClosed = false), moment, session, JsonObject(emptyMap()))
                assertEquals(HookAnswer.Pass, open, "`$reply`")
            }
        }
    }

    @Test
    fun `an empty replacement and a model given as text are answers`() {
        val answers = listOf(
            Triple(HookMoment.ON_STOP, """{"answer":"replace","text":""}""", HookAnswer.Replace("")),
            Triple(HookMoment.SESSION_START, """{"answer":"model","text":"m"}""", HookAnswer.ChooseModel("m")),
        )
        answers.forEach { (moment, reply, expected) ->
            withHttpWorker(reply) { url ->
                val answer = runs(mutableListOf())
                    .one(httpSpec(url, moment, failClosed = true), moment, session, JsonObject(emptyMap()))
                assertEquals(expected, answer)
            }
        }
    }

    @Test
    fun `a mode's own hook that blocks past its limit, deaf to interrupts, does not hold the turn`() = runBlocking {
        val release = CompletableFuture<Unit>()
        // join waits through an interrupt; the hook answers by itself only long past its limit
        release.completeOnTimeout(Unit, STUCK_S, TimeUnit.SECONDS)
        val stuck = HookSpec(
            mode = "guard",
            moment = HookMoment.REQUEST,
            order = 0,
            timeoutMs = SHORT_MS,
            failClosed = true,
            worker = HookWorker.InProcess(
                HookRun {
                    release.join()
                    HookAnswer.Pass
                },
            ),
        )

        val answer = runs(mutableListOf()).one(stuck, HookMoment.REQUEST, session, JsonObject(emptyMap()))

        assertFalse(release.isDone, "the turn waited for the hook to finish")
        assertTrue(answer is HookAnswer.Refuse && "timed out after $SHORT_MS ms" in answer.reason, "$answer")
        assertTrue(release.complete(Unit))
    }

    @Test
    fun `wrong-phase worker and in-process answers obey failClosed`() {
        withHttpWorker("""{"answer":"rewrite","body":{"model":"x"}}""") { url ->
            val closedLogs = mutableListOf<String>()
            val closed = runs(closedLogs).one(
                httpSpec(url, HookMoment.SESSION_START, failClosed = true),
                HookMoment.SESSION_START,
                session,
                JsonObject(emptyMap()),
            )
            assertTrue(
                closed is HookAnswer.Refuse && "answered for another moment" in closed.reason,
                "failClosed=true must refuse wrong-phase worker answer, got $closed",
            )

            val openLogs = mutableListOf<String>()
            val open = runs(openLogs).one(
                httpSpec(url, HookMoment.SESSION_START, failClosed = false),
                HookMoment.SESSION_START,
                session,
                JsonObject(emptyMap()),
            )
            assertEquals(HookAnswer.Pass, open)
            assertTrue(openLogs.any { "answered for another moment" in it }, openLogs.joinToString())
        }

        runBlocking {
            val closedInProcess = HookSpec(
                mode = "guard",
                moment = HookMoment.REQUEST,
                order = 0,
                timeoutMs = TIMEOUT_MS,
                failClosed = true,
                worker = HookWorker.InProcess(HookRun { HookAnswer.AddContext("wrong phase") }),
            )
            val closed = runs(mutableListOf()).one(
                closedInProcess,
                HookMoment.REQUEST,
                session,
                JsonObject(mapOf("model" to JsonPrimitive("m"))),
            )
            assertTrue(
                closed is HookAnswer.Refuse && "answered for another moment" in closed.reason,
                "failClosed=true must refuse wrong-phase in-process answer, got $closed",
            )
        }
    }
}

private const val HTTP_OK = 200
private const val TIMEOUT_MS = 5_000L
private const val SHORT_MS = 100L
private const val STUCK_S = 20L
