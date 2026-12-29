// NEW: the daemon-level wall under the auth-kind/dialect compatibility matrix. A registered kind
// on an incompatible dialect takes that head off at the start, with a reason naming the kind and the
// dialect. The daemon and the valid sibling keep serving: the invalid head is off, by name, rather
// than silently falling through to ApiKeyAuthProvider.
package splice.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.core.topology.Topology
import splice.core.util.HandledFailures
import splice.head.awaitListening
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

/** The caller's own credential, which a client-auth head forwards as it came. */
private const val CALLER = "Bearer callers-own-credential"

/** An Anthropic Messages upstream, just enough for the passthrough head to complete one turn. It answers only the
 *  caller's own bearer. */
private class TinyAnthropicUpstream {
    private val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun start() {
        server.executor = pool
        server.createContext("/") { ex ->
            val _ = ex.requestBody.readAllBytes()
            val known = ex.requestHeaders["Authorization"] == listOf(CALLER)
            ex.responseHeaders.add("Content-Type", if (known) "text/event-stream" else "application/json")
            ex.sendResponseHeaders(if (known) 200 else 401, 0)
            val refusal = """{"type":"error","error":{"type":"authentication_error","message":"wrong bearer"}}"""
            if (!known) ex.responseBody.write(refusal.toByteArray())
            val frames = listOf(
                """{"type":"message_start","message":{"usage":{"input_tokens":1}}}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text"}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                """{"type":"message_stop"}""",
            )
            if (known) frames.forEach { ex.responseBody.write("data: $it\n\n".toByteArray()) }
            HandledFailures.recordResult(runCatching { ex.responseBody.close() }, "test.anthropic_upstream.close_body")
            HandledFailures.recordResult(runCatching { ex.close() }, "test.anthropic_upstream.close_exchange")
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthDialectCompatibilityBootTest {
    private val upstream = TinyAnthropicUpstream()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var topology: Topology
    private val controlPort = TestPorts.reserve()
    private val passthroughPort = TestPorts.reserve()
    private val strayPort = TestPorts.reserve()

    // `stray` declares a registered kind on an incompatible dialect; the start leaves this head out,
    // before the chat arm can silently reinterpret it as API-key auth.
    private fun topologyToml(): String = """
        [daemon]
        control_port = $controlPort

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "${upstream.baseUrl}"
        auth = { kind = "client" }
        extra_headers = { anthropic-version = "2023-06-01" }
        [[providers.anthropic.models]]
        id = "claude-fable-5"
        context_window = 200000

        [providers.stray]
        dialect = "openai-chat"
        base_url = "${upstream.baseUrl}"
        auth = { kind = "client" }
        [[providers.stray.models]]
        id = "some/model"
        context_window = 128000

        [heads.claude-splice]
        provider = "anthropic"
        port = $passthroughPort
        discovery_prefix = "claude-splice--"
        pinned_model = "claude-fable-5"

        [heads.stray]
        provider = "stray"
        port = $strayPort
        discovery_prefix = "claude-stray--"
        pinned_model = "some/model"
    """.trimIndent()

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        upstream.start()
        val config = Files.writeString(tmp.resolve("splice.toml"), topologyToml())
        topology = TopologyLoader.loadForBoot(config).topology
        daemon = Daemon(
            topology = topology,
            statePaths = StatePaths(baseOverride = tmp.resolve("state")),
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        runBlocking { daemon.start() }
        awaitListening(controlPort, passthroughPort)
    }

    @AfterAll
    fun tearDown() {
        runBlocking { daemon.stop() }
        client.close()
        upstream.stop()
    }

    @Test
    fun `an incompatible known kind takes only that head off and names the rejected tuple`() = runBlocking {
        val health = Json.parseToJsonElement(
            client.get("http://127.0.0.1:$controlPort/health").bodyAsText(),
        ).jsonObject
        assertEquals(1, health.getValue("heads").jsonPrimitive.content.toInt())
        assertEquals(1, health.getValue("readyHeads").jsonPrimitive.content.toInt())
        assertEquals(0, health.getValue("failedHeads").jsonPrimitive.content.toInt())

        val off = topology.off.single { it.part == "heads.stray" }.text()
        assertTrue(off.contains("client") && off.contains("openai-chat"), off)

        // A streaming turn answers 200 before its upstream does, so the turn's own words and its clean end are read.
        val turn = client.post("http://127.0.0.1:$passthroughPort/v1/messages") {
            header("Authorization", CALLER)
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-splice--claude-fable-5","max_tokens":16,"stream":true,""" +
                    """"messages":[{"role":"user","content":"hi"}]}""",
            )
        }.bodyAsText()
        val events = turn.lines().filter { it.startsWith("data: ") }
            .map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
        val said = events.mapNotNull { it["delta"]?.jsonObject?.get("text")?.jsonPrimitive?.content }
        val types = events.map { it.getValue("type").jsonPrimitive.content }
        assertEquals(listOf("ok"), said, "the valid sibling serves the caller: $turn")
        assertEquals("message_stop", types.last(), turn)
        assertFalse("error" in types, turn)
    }
}
