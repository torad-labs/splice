package splice.head.observe

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receive
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ObservedUsage
import splice.core.turn.TERMINAL_DOOR
import splice.core.turn.TurnLifecycleDecision
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.core.turn.TurnTransport
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.GatewayTurn
import splice.head.HeadDeps
import splice.head.ProviderRuntime
import splice.head.awaitListening
import splice.head.headDeps
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.Waiter
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private const val PRE_MODEL = "pre-dispatch-model"
private const val PRE_SESSION = "session-pre-dispatch"
private const val PRE_OWNER = "ea0cef22-6e37-4092-8b79-f32e58304181"

class TurnLifecyclePreDispatchTest(@param:TempDir private val root: Path) {

    @Test
    fun `terminal door pre-dispatch denial returns 403 and 409 without touching upstream and admits matching pins`() =
        runTest {
            val posted = CopyOnWriteArrayList<String>()
            val seenHeaders = CopyOnWriteArrayList<Set<String>>()
            val source = gateSource(seenHeaders)
            val upstream = startUpstream(posted)
            val deps = headDeps(
                tmp = root,
                upstream = UpstreamClient(totalTimeoutMs = 30_000L, pacing = RetryPacing(waiter = Waiter { })),
                seams = HeadDeps.HeadSeams(
                    session = HeadDeps.SessionSeams(lifecycleSource = source, modeHead = "native"),
                ),
            )
            val runtime = ProviderRuntime(provider(upstream), deps)
            runtime.open()
            val door = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                routing {
                    post("/v1/messages") {
                        val bytes = call.receive<ByteArray>()
                        runtime.serve(call, GatewayTurn(bytes, TERMINAL_DOOR, clientWindow = null))
                    }
                }
            }.start(wait = false)
            try {
                val port = door.engine.resolvedConnectors().single().port
                awaitListening(port)
                verifyPreDispatchResponses(port, posted, seenHeaders)
            } finally {
                door.stop(0, 0)
                runtime.stop()
                upstream.stop(0)
            }
        }

    private fun gateSource(seenHeaders: CopyOnWriteArrayList<Set<String>>) = object : TurnLifecycleSource {
        override fun begin(start: TurnLifecycleStart): TurnLifecycleObserver? = null

        override fun observedHeaderPrefixes(): Set<String> = setOf("x-qgre-")

        override fun admit(start: TurnLifecycleStart): TurnLifecycleDecision {
            seenHeaders += start.headers.keys
            return when (start.headers["x-qgre-policy-epoch"]?.singleOrNull()) {
                "7" -> TurnLifecycleDecision.Admitted(NoopObserver)
                "stale" -> TurnLifecycleDecision.Denied(409, "stale rollout epoch", "pin_mismatch")
                else -> TurnLifecycleDecision.Denied(403, "missing rollout epoch", "pin_missing")
            }
        }
    }

    private fun startUpstream(posted: CopyOnWriteArrayList<String>): HttpServer {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/v1/messages") { exchange ->
            posted += exchange.requestBody.use { it.readAllBytes() }.decodeToString()
            val sse = listOf(
                "message_start" to """{"message":{"id":"msg_1","model":"$PRE_MODEL","usage":{"input_tokens":1}}}""",
                "content_block_start" to """{"index":0,"content_block":{"type":"text","text":""}}""",
                "content_block_delta" to """{"index":0,"delta":{"type":"text_delta","text":"ok"}}""",
                "content_block_stop" to """{"index":0}""",
                "message_delta" to """{"delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                "message_stop" to "{}",
            ).joinToString("") { (type, fields) ->
                val tail = if (fields == "{}") "}" else ",${fields.drop(1)}"
                "event: $type\ndata: {\"type\":\"$type\"$tail\n\n"
            }
            val bytes = sse.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        upstream.start()
        return upstream
    }

    private suspend fun verifyPreDispatchResponses(
        port: Int,
        posted: CopyOnWriteArrayList<String>,
        seenHeaders: CopyOnWriteArrayList<Set<String>>,
    ) {
        val userId = """{\"device_id\":\"d\",\"account_uuid\":\"a\",\"session_id\":\"$PRE_SESSION\"}"""
        val body = """{"model":"$PRE_MODEL","stream":false,"max_tokens":16,""" +
            """"metadata":{"user_id":"$userId"},"messages":[{"role":"user","content":"hi"}]}"""
        HttpClient(CIO).use { client ->
            val r403 = client.post("http://127.0.0.1:$port/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                header("x-api-key", "test-inference-token")
                header("Cookie", "session=secret")
                header("x-claude-code-session-id", PRE_SESSION)
                header("x-splice-launch-owner", PRE_OWNER)
                setBody(body)
            }
            val body403 = r403.bodyAsText()
            assertEquals(403, r403.status.value, "body=$body403")
            assertEquals("false", r403.headers["x-should-retry"])
            assertTrue(body403.contains("missing rollout epoch"))
            assertTrue(posted.isEmpty(), "denied 403 /v1/messages call must never reach upstream serving")
            assertFalse(seenHeaders.last().any { it.equals("authorization", ignoreCase = true) })
            assertFalse(seenHeaders.last().any { it.equals("x-api-key", ignoreCase = true) })
            assertFalse(seenHeaders.last().any { it.equals("cookie", ignoreCase = true) })

            val r409 = client.post("http://127.0.0.1:$port/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                header("x-claude-code-session-id", PRE_SESSION)
                header("x-splice-launch-owner", PRE_OWNER)
                header("x-qgre-policy-epoch", "stale")
                setBody(body)
            }
            assertEquals(409, r409.status.value)
            assertEquals("false", r409.headers["x-should-retry"])
            assertTrue(r409.bodyAsText().contains("stale rollout epoch"))
            assertTrue(posted.isEmpty(), "denied 409 /v1/messages call must never reach upstream serving")

            val r200 = client.post("http://127.0.0.1:$port/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                header("x-claude-code-session-id", PRE_SESSION)
                header("x-splice-launch-owner", PRE_OWNER)
                header("x-qgre-policy-epoch", "7")
                setBody(body)
            }
            assertEquals(200, r200.status.value)
            assertEquals(1, posted.size)
        }
    }

    private fun provider(upstream: HttpServer): PassthroughProvider = PassthroughProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "native", label = "native"),
            catalog = ModelCatalog(
                "fixture--",
                listOf(ModelEntry(PRE_MODEL, "Native", contextWindow = 200_000)),
                200_000,
            ),
            pinnedModel = PRE_MODEL,
            auth = object : RefreshableAuthProvider {
                override suspend fun credentials(): Credentials = Credentials.ApiKey("upstream-secret", "x-api-key", "")
                override suspend fun refresh(): Credentials = credentials()
                override suspend fun describe(): AuthDescription = AuthDescription(true, "upstream")
            },
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
            watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
        ),
        quirks = PassthroughQuirks(providerTag = "native"),
    )

    private object NoopObserver : TurnLifecycleObserver {
        override fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long) = Unit
        override fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?) = Unit
    }
}
