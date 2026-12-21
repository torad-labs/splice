package splice.app.server

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.cli.server.ServerCommand
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.UpstreamConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.dialect.chat.ChatReadinessProbe
import splice.head.awaitListening
import splice.server.pool.PoolReadiness
import splice.server.pool.UpstreamPools
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** End-to-end test for Issue #885 Gap 2: `[server.upstreams.<provider>]` reloads server URLs at runtime without
 *  restarting the daemon; in-flight turns finish on the old address, session stickiness follows `name` to the new
 *  address, empty lists return 503 cleanly, and malformed reloads keep the last-known-good server serving. */
class ServerDynamicUpstreamsTest {
    @TempDir
    private lateinit var dir: Path

    @Test
    fun `in-flight turn finishes on old address while next turn in same session follows server name to new address`() =
        runBlocking {
            val oldStarted = CountDownLatch(1)
            val releaseOld = CountDownLatch(1)
            val oldBox = ChatBoxServer("old-box", onChat = {
                oldStarted.countDown()
                releaseOld.await(10, TimeUnit.SECONDS)
            })
            val restoredList = RestoredModelList()
            val newBox = ChatBoxServer("new-box", onModels = restoredList::respond)
            val server = DynamicUpstreamsServer(dir)
            try {
                server.writeUpstreams("""[{"name":"gpu-1","url":"${oldBox.baseUrl}"}]""")
                server.start()
                val admin = server.mint("ops@team.example")
                val original = server.awaitModelReady(admin, "team-model", "gpu-1").getValue("gpu-1")

                // Start turn 1 on session "sess-1" and pause it mid-flight on old-box (gpu-1).
                val inflight = server.turnAsync("/claude-dyn/v1/messages", sessionId = "sess-1", prompt = "turn one")
                assertTrue(oldStarted.await(10, TimeUnit.SECONDS), "first turn should reach old-box")

                // While turn 1 is in flight, hot-swap gpu-1's URL to new-box and add gpu-2 without restarting.
                val secondBox = ChatBoxServer("gpu-2-box")
                try {
                    val swapped = """[{"name":"gpu-2","url":"${secondBox.baseUrl}"},""" +
                        """{"name":"gpu-1","url":"${newBox.baseUrl}"}]"""
                    server.writeUpstreams(swapped)
                    // Both members must have published the model: one cannot stand in for the other.
                    val replacement = server.awaitModelReady(admin, "team-model", "gpu-1", "gpu-2").getValue("gpu-1")
                    assertNotEquals(original["generation"], replacement["generation"])

                    // Turn 2 in the SAME session follows the server name "gpu-1" to new-box (gpu-2 is listed first).
                    val second = server.turn("/claude-dyn/v1/messages", sessionId = "sess-1", prompt = "turn two")
                    assertEquals(200, second.statusCode(), second.body())
                    assertTrue("new-box" in second.body(), second.body())

                    // OpenAI chat route also serves from the updated directory without restart.
                    server.writeUpstreams("""[{"name":"gpu-1","url":"${newBox.baseUrl}"}]""")
                    server.awaitUpstreamCount(1)
                    val openAi = server.turn("/claude-dyn/v1/chat/completions", prompt = "openai turn")
                    assertEquals(200, openAi.statusCode(), openAi.body())
                    assertTrue("new-box" in openAi.body(), openAi.body())

                    // Release old-box: the in-flight turn finishes cleanly on the old address!
                    releaseOld.countDown()
                    val first = inflight.get(10, TimeUnit.SECONDS)
                    assertEquals(200, first.statusCode(), first.body())
                    assertTrue("old-box" in first.body(), first.body())

                    verifyMalformedAndEmptyRecovery(server, admin, newBox.baseUrl, restoredList)
                } finally {
                    secondBox.stop()
                }
            } finally {
                releaseOld.countDown()
                restoredList.release()
                server.close()
                oldBox.stop()
                newBox.stop()
            }
        }

    @Test
    fun `an outstanding model response cannot follow an address removed and added back under the same name`() =
        runTest {
            val pools = UpstreamPools(backgroundScope, LogSink {})
            pools.configure(ServerProbe(), dir, dynamic = setOf("box"))
            val provider = ProviderConfig(Dialect.OPENAI_CHAT, auth = AuthConfig(kind = "api-key"))
            pools.of("box", provider, noLogin()) { emptyMap() }

            val first = AtomicBoolean(true)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val exited = CountDownLatch(1)
            val box = ChatBoxServer("restarted", onModels = {
                if (first.getAndSet(false)) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    exited.countDown()
                    """{"data":[{"id":"stale"}]}"""
                } else {
                    """{"data":[{"id":"current"}]}"""
                }
            })
            val member = UpstreamConfig("reused", box.baseUrl)
            try {
                withContext(Dispatchers.Default) {
                    pools.update("box", listOf(member))
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    val pending = checkNotNull(pools.modelSnapshot("box")).members.single()
                    assertTrue(pending.probe.healthy)
                    assertTrue(pending.probe.checked)
                    assertNull(pending.models)

                    pools.update("box", emptyList())
                    assertTrue(checkNotNull(pools.modelSnapshot("box")).members.isEmpty())
                    pools.update("box", listOf(member))
                    val current = awaitModel(pools, "current")
                    assertNotEquals(pending.probe.identity, current.members.single().probe.identity)

                    release.countDown()
                    assertTrue(exited.await(10, TimeUnit.SECONDS))
                    assertEquals(current, pools.modelSnapshot("box"))
                }
            } finally {
                release.countDown()
                box.stop()
            }
        }

    private suspend fun awaitModel(pools: UpstreamPools, id: String) = withTimeout(10_000) {
        var snapshot = checkNotNull(pools.modelSnapshot("box"))
        while (snapshot.models.map { it.id } != listOf(id)) {
            delay(API_CHECK_INTERVAL_MS)
            snapshot = checkNotNull(pools.modelSnapshot("box"))
        }
        snapshot
    }

    private fun noLogin() = PoolReadiness(
        ChatReadinessProbe("max_tokens"),
        object : AuthProvider {
            override suspend fun credentials(): Credentials? = null

            override suspend fun describe(): AuthDescription = AuthDescription(false, "api-key")
        },
        emptyMap(),
    )

    private suspend fun verifyMalformedAndEmptyRecovery(
        server: DynamicUpstreamsServer,
        admin: String,
        baseUrl: String,
        restoredList: RestoredModelList,
    ) {
        val prior = server.readinessMembers(admin).getValue("gpu-1")
        // Malformed file preserves last-known-good server and keeps serving.
        server.writeUpstreams("{not valid json")
        val duringBad = server.turn("/claude-dyn/v1/messages", sessionId = "sess-1", prompt = "turn three")
        assertEquals(200, duringBad.statusCode(), duringBad.body())
        assertTrue("new-box" in duringBad.body(), duringBad.body())

        // Empty list clears the pool and returns clean 503 until a server returns.
        server.writeUpstreams("[]")
        server.awaitUpstreamCount(0)
        val empty = server.turn("/claude-dyn/v1/messages", sessionId = "sess-1", prompt = "turn four")
        assertEquals(503, empty.statusCode(), empty.body())
        val emptyOpenAi = server.turn("/claude-dyn/v1/chat/completions", prompt = "empty openai")
        assertEquals(503, emptyOpenAi.statusCode(), emptyOpenAi.body())

        restoredList.hold()
        server.writeUpstreams("""{"upstreams":[{"name":"gpu-1","url":"$baseUrl"}]}""")
        // The old health-only barrier can already succeed with the new generation's model response still held.
        val warming = server.awaitChecked(admin, "gpu-1")
        assertNotEquals(prior["generation"], warming["generation"])
        assertEquals(JsonNull, warming["models"])

        restoredList.release()
        val published = server.awaitModelReady(admin, "team-model", "gpu-1").getValue("gpu-1")
        assertEquals(warming["generation"], published["generation"])
        val recovered = server.turn("/claude-dyn/v1/messages", sessionId = "sess-1", prompt = "turn five")
        assertEquals(200, recovered.statusCode(), recovered.body())
        assertTrue("new-box" in recovered.body(), recovered.body())
    }
}

/** Holds the loopback model response only after the tested address has been fully removed. */
private class RestoredModelList {
    private val released = CountDownLatch(1)
    private val held = AtomicBoolean(false)

    fun hold() = held.set(true)

    fun release() = released.countDown()

    fun respond(): String {
        if (held.get()) check(released.await(10, TimeUnit.SECONDS)) { "the restored roster was never released" }
        return TEAM_MODEL_ROSTER
    }
}

internal class ChatBoxServer(
    private val label: String,
    private val onChat: () -> Unit = {},
    private val onModels: () -> String = { TEAM_MODEL_ROSTER },
) {
    private val handlers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/health") { exchange ->
            exchange.use {
                val ok = """{"status":"ok"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.write(ok)
            }
        }
        createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                val body = exchange.requestBody.use { stream -> stream.readBytes().decodeToString() }
                check(body.isNotEmpty())
                onChat()
                val streamed = "\"stream\":true" in body.replace(" ", "")
                val type = if (streamed) "text/event-stream" else "application/json"
                val reply = if (streamed) streamReply() else wholeReply()
                val bytes = reply.toByteArray()
                exchange.responseHeaders.add("Content-Type", type)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
        createContext("/v1/models") { exchange ->
            exchange.use {
                val body = onModels().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        executor = handlers
        start()
    }

    private fun wholeReply(): String =
        """{"id":"c1","object":"chat.completion","model":"team-model",""" +
            """"choices":[{"index":0,"message":{"role":"assistant","content":"answer from $label"},""" +
            """"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}"""

    private fun streamReply(): String =
        "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"team-model\"," +
            "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"answer from $label\"}," +
            "\"finish_reason\":null}]}\n\n" +
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"team-model\"," +
            "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"team-model\"," +
            "\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}\n\n" +
            "data: [DONE]\n\n"

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

    fun stop() {
        server.stop(0)
        handlers.shutdownNow()
    }
}

internal class DynamicUpstreamsServer(
    private val dir: Path,
    private val headless: Boolean = false,
    private val maxAtMember: Int = 0,
    private val disableDiscovery: Boolean = false,
    private val alternateBase: String? = null,
) {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val upstreamsFile = dir.resolve("upstreams.json")
    private val stateDir = dir.resolve("state")
    private val paths = StatePaths(baseOverride = stateDir)
    private val http = HttpClient.newHttpClient()
    private val config = dir.resolve("splice.toml")
    private val daemon: Daemon
    private lateinit var key: String

    init {
        val providerKey = Files.writeString(dir.resolve("box.key"), "box-key")
        val command = if (headless) "box" else "claude-dyn"
        val commands = listOfNotNull(command, "other".takeIf { alternateBase != null }).joinToString(", ") { "\"$it\"" }
        // Deliberately omits BOTH base_url and static [[providers.box.upstreams]]!
        val toml = """
            [daemon]
            control_port = $control
            [server]
            listen = "127.0.0.1:$listen"
            commands = [$commands]
            admins = ["ops@team.example"]
            [server.aliases]
            "/v1" = "${if (headless) "box" else "claude-dyn"}"
            [server.limits]
            inflight_per_upstream = $maxAtMember
            [server.upstreams.box]
            file = "upstreams.json"
            every_seconds = 1

            [providers.box]
            dialect = "openai-chat"
            local = false
            auth = { kind = "api-key", file = "$providerKey" }
            health_seconds = 1
            ${if (disableDiscovery) """discovery = { exclude = ["*"] }""" else ""}
            [[providers.box.models]]
            id = "team-model"
            context_window = 131072
        """.trimIndent() + alternateConfig(providerKey) + if (headless) "" else "\n" + headConfig()
        Files.writeString(config, toml)
        daemon = Daemon(TopologyLoader.parse(toml), statePaths = paths, log = {}, topologyPath = config)
    }

    private fun alternateConfig(key: Path): String {
        val base = alternateBase ?: return ""
        return "\n" + """
            [providers.other]
            dialect = "openai-chat"
            base_url = "$base"
            auth = { kind = "api-key", file = "$key" }
            [[providers.other.models]]
            id = "team-model"
            context_window = 131072
        """.trimIndent()
    }

    private fun headConfig() = """
        [heads.box]
        provider = "box"
        port = ${TestPorts.reserve()}
        discovery_prefix = "claude-dyn--"
        pinned_model = "team-model"
        [heads.box.claude]
        command = "claude-dyn"
    """.trimIndent()

    suspend fun start() {
        daemon.start()
        awaitListening(control, listen)
        key = mint("ola@example.com")
    }

    fun mint(person: String): String = serverCommand(listOf("key", "create", "--person", person))

    fun keyAllowedOn(person: String, command: String): String = mint(person).also {
        serverCommand(listOf("person", "set", person, "--commands", command))
    }

    fun teamDoorTurn(model: String, teamKey: String): HttpResponse<String> {
        val request = turnRequest("/door/v1/messages", null, "hi", "claude-box--$model", teamKey)
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun serverCommand(args: List<String>): String {
        val env = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "$stateDir", "HOME" to "$dir")
        val printed = StringBuilder()
        val command = ServerCommand(
            TerminalOutput { printed.appendLine(it) },
            TerminalOutput { },
            EnvReader { env[it] },
        )
        assertEquals(0, command.run(args), printed.toString())
        return printed.lines().first()
    }

    fun doorTurn(model: String): HttpResponse<String> {
        val key = FileHeldKey(paths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
        val body = """{"model":"claude-box--$model","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}"""
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$control/door/v1/messages"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun readiness(admin: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/server/readiness"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $admin")
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun readinessMembers(admin: String): Map<String, JsonObject> {
        val reply = readiness(admin)
        assertTrue(reply.statusCode() == 200 || reply.statusCode() == 503, reply.body())
        return Json.parseToJsonElement(reply.body()).jsonObject.getValue("pools").jsonArray.single().jsonObject
            .getValue("members").jsonArray.map { it.jsonObject }
            .associateBy { it.getValue("name").jsonPrimitive.content }
    }

    suspend fun awaitModelReady(admin: String, model: String, vararg names: String): Map<String, JsonObject> {
        val id = JsonPrimitive(model)
        return awaitObservation {
            readinessMembers(admin).takeIf { members ->
                names.all { name -> (members[name]?.get("models") as? JsonArray)?.contains(id) == true }
            }
        }
    }

    suspend fun awaitChecked(admin: String, name: String): JsonObject = awaitObservation {
        readinessMembers(admin)[name]?.takeIf { it["readiness"] == JsonPrimitive("ready") }
    }

    fun writeUpstreams(json: String) {
        Files.writeString(upstreamsFile, json)
    }

    private suspend fun <T : Any> awaitObservation(read: () -> T?): T = withTimeout(10_000) {
        var observed = read()
        while (observed == null) {
            delay(API_CHECK_INTERVAL_MS)
            observed = read()
        }
        observed
    }

    suspend fun awaitUpstreamCount(expected: Int) = withTimeout(10_000) {
        while (upstreams().getValue("upstreams").jsonArray.size != expected) {
            delay(API_CHECK_INTERVAL_MS)
        }
    }

    fun openAiModels(id: String? = null): HttpResponse<String> {
        val suffix = id?.let { "/$it" }.orEmpty()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/v1/models$suffix"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun turn(
        path: String,
        sessionId: String? = null,
        prompt: String = "hi",
        model: String = "team-model",
    ): HttpResponse<String> {
        val request = turnRequest(path, sessionId, prompt, model)
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun turnAsync(
        path: String,
        sessionId: String? = null,
        prompt: String = "hi",
        model: String = "team-model",
    ): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(turnRequest(path, sessionId, prompt, model), HttpResponse.BodyHandlers.ofString())

    suspend fun close() {
        daemon.stop()
        http.close()
    }

    private fun turnRequest(
        path: String,
        sessionId: String?,
        prompt: String,
        model: String,
        teamKey: String = key,
    ): HttpRequest {
        val body = """{"model":"$model","max_tokens":32,"messages":[{"role":"user","content":"$prompt"}]}"""
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen$path"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $teamKey")
            .header("Content-Type", "application/json")
            .apply { sessionId?.let { header("X-Claude-Code-Session-Id", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
    }

    private fun upstreams(): JsonObject {
        val ask = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$control/api/server/upstreams"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer ${MgmtKey(paths).get()}")
            .GET()
            .build()
        val reply = http.send(ask, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, reply.statusCode(), reply.body())
        return Json.parseToJsonElement(reply.body()).jsonObject
    }
}

private const val TEAM_MODEL_ROSTER = """{"data":[{"id":"team-model"}]}"""
private const val API_CHECK_INTERVAL_MS = 50L
