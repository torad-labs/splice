// Regression tests for provider boot isolation and local-runtime window clamping:
// 1. A local vLLM server reporting a smaller max_model_len than splice.toml declares must NEVER
//    crash the daemon or block sibling providers; the daemon boots cleanly, serves all providers,
//    and caps the local model's context window to what the runtime serves.
// 2. Any provider throwing IllegalStateException (or another RuntimeException) during gateway
//    assembly is isolated into unbuilt() so sibling providers still open and serve.
// 3. LocalRowFindings are boot warnings (ConfigRead.Ready), never boot refusals.
// 4. A provider that is off at the start (its certificate file is gone) is never contacted.
package splice.app.head

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.app.desktop.gatewayTraceStores
import splice.app.head.books.QuotaPollSeams
import splice.app.provider.HeadBuildInputs
import splice.app.provider.LiveRosterCatalog
import splice.app.provider.ProviderAssembly
import splice.auth.SignInPlanner
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.core.topology.TopologyFinding
import splice.head.awaitListening
import splice.storage.config.ConfigService
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import splice.topology.LocalRowFindings
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class ServedProviderBootIsolationDaemonTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a local vLLM runtime serving a smaller max_model_len boots the whole daemon and caps the window`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val controlPort = TestPorts.reserve()
        val vllm = startFakeVllm(modelId = "local-mini", maxModelLen = 10240)
        val sibling = FormatProvider(Format.CHAT, "sibling-1", "sibling-ok")
        val client = HttpClient(CIO)
        val logged = CopyOnWriteArrayList<String>()
        try {
            val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
            val toml = vllmTopology(controlPort, vllm.address.port, sibling.baseUrl, writeKeyFile(tmp))
            val daemon = Daemon(
                topology = TopologyLoader.parse(toml),
                statePaths = statePaths,
                log = { logged.add(it) },
                refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                startup = DaemonStartup(traceStores = gatewayTraceStores(statePaths)),
            )
            daemon.start()
            try {
                awaitListening(controlPort)
                assertHealthy(client, controlPort)
                val doorKey = FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
                val mgmtKey = MgmtKey(statePaths).get()
                assertServedModels(client, controlPort, doorKey, mgmtKey)
                assertTurnReply(client, controlPort, doorKey, "claude-sibling--sibling-1", "sibling-ok")
                assertTurnReply(client, controlPort, doorKey, "claude-localvllm--local-mini", "vllm-ok")
                assertTrue(
                    logged.any { it.contains("runtime serves 10240") && it.contains("booting anyway") },
                    "mismatch logged cleanly:\n${logged.joinToString("")}",
                )
            } finally {
                daemon.stop()
            }
        } finally {
            vllm.stop(0)
            sibling.stop()
            client.close()
        }
    }

    @Test
    fun `an IllegalStateException in one provider never aborts ServedProviderAssembly open`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val scope = CoroutineScope(Job())
        val logs = mutableListOf<String>()
        try {
            val served = buildThrowingAssembly(tmp, scope, logs)
            served.open(emptySet())
            assertEquals(listOf("healthy"), served().map { it.key })
            assertTrue("broken" in served.unbuilt(), "broken provider recorded in unbuilt: ${served.unbuilt()}")
            assertTrue(logs.any { it.contains("[broken] not served by the gateway:") }, "$logs")
            served.running().forEach { it.stop() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `local runtime findings are boot warnings and never refuse boot`(@TempDir tmp: Path) {
        val toml = """
            [providers.localvllm]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:8103/v1"
            local = true
            auth = { kind = "api-key", env = "TEST_LOCAL_KEY" }
            [[providers.localvllm.models]]
            id = "local-mini"
            context_window = 32768
        """.trimIndent()
        val runtimeMismatch = LocalRowFindings {
            listOf(
                TopologyFinding(
                    "providers.localvllm.models[local-mini].context_window",
                    "the vLLM runtime at this provider's base_url refuses it: " +
                        "declares context_window 32768, runtime serves 10240",
                ),
            )
        }

        val read = ConfigFindings.read(toml, tmp, tmp, runtimeMismatch)

        val ready = read as? ConfigRead.Ready
            ?: throw AssertionError("local runtime mismatch must never refuse boot, got: $read")
        assertTrue(
            ready.warnings.any { it.message.contains("runtime serves 10240") },
            "mismatch is surfaced as a boot warning: ${ready.warnings}",
        )
    }

    /** The pair: nothing is sent to a provider whose certificate file is gone, neither a model list nor a turn, and the
     *  same provider without that line is asked for both. The provider beside it answers a turn each time. */
    @Test
    fun `a provider whose certificate file is gone is sent nothing, and the one beside it answers`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val gone = tmp.resolve("gone.pem").toString().replace("\\", "/")

        assertEquals(emptyList<String>(), sentToLocal(tmp.resolve("off"), "ca_file = \"$gone\""))
        assertEquals(setOf("/v1/models", "/v1/chat/completions"), sentToLocal(tmp.resolve("on"), "").toSet())
    }

    /** Every request the local provider saw, by path, over a daemon's start and one turn asked of each provider, with
     *  [line] added to its table. */
    private suspend fun sentToLocal(root: Path, line: String): List<String> {
        val seen = CopyOnWriteArrayList<String>()
        val controlPort = TestPorts.reserve()
        val vllm = startFakeVllm(modelId = "local-mini", maxModelLen = 32768, seen = seen)
        val sibling = FormatProvider(Format.CHAT, "sibling-1", "sibling-ok")
        val client = HttpClient(CIO)
        val statePaths = StatePaths(baseOverride = root.resolve("state"))
        val key = writeKeyFile(Files.createDirectories(root))
        val toml = vllmTopology(controlPort, vllm.address.port, sibling.baseUrl, key)
        val config = Files.writeString(root.resolve("splice.toml"), toml.replace("local = true", "local = true\n$line"))
        val daemon = Daemon(
            topology = TopologyLoader.loadForBoot(config).topology,
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            startup = DaemonStartup(traceStores = gatewayTraceStores(statePaths)),
        )
        try {
            daemon.start()
            awaitListening(controlPort)
            val doorKey = FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
            assertTurnReply(client, controlPort, doorKey, "claude-sibling--sibling-1", "sibling-ok")
            val _ = turn(client, controlPort, doorKey, "claude-localvllm--local-mini")
        } finally {
            daemon.stop()
            vllm.stop(0)
            sibling.stop()
            client.close()
        }
        return seen
    }

    private fun writeKeyFile(tmp: Path): String = tmp.resolve("key.json")
        .also { Files.writeString(it, """{"api_key":"test-key"}""") }
        .toString()
        .replace("\\", "/")

    private fun vllmTopology(controlPort: Int, vllmPort: Int, siblingUrl: String, keyPath: String): String = """
        [daemon]
        control_port = $controlPort

        [providers.localvllm]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:$vllmPort/v1"
        local = true
        auth = { kind = "api-key", file = "$keyPath" }
        [[providers.localvllm.models]]
        id = "local-mini"
        context_window = 32768

        [providers.sibling]
        dialect = "openai-chat"
        base_url = "$siblingUrl"
        local = false
        auth = { kind = "api-key", file = "$keyPath" }
        [[providers.sibling.models]]
        id = "sibling-1"
        context_window = 200000
    """.trimIndent()

    private suspend fun assertHealthy(client: HttpClient, controlPort: Int) {
        val health = json.parseToJsonElement(
            client.get("http://127.0.0.1:$controlPort/health").bodyAsText(),
        ).jsonObject
        assertEquals("true", health["ok"]?.jsonPrimitive?.content)
    }

    private suspend fun assertServedModels(client: HttpClient, controlPort: Int, doorKey: String, mgmtKey: String) {
        val response = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
            header("Authorization", "Bearer $doorKey")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val modelRows = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty().map { it.jsonObject }
        val models = modelRows.map { it["id"]?.jsonPrimitive?.content }
        assertTrue("claude-localvllm--local-mini" in models, "local model served: $models")
        assertTrue("claude-sibling--sibling-1" in models, "sibling model served: $models")

        val gateway = client.get("http://127.0.0.1:$controlPort/api/gateway") {
            header("Authorization", "Bearer $mgmtKey")
        }
        val gatewayBody = gateway.bodyAsText()
        assertEquals(200, gateway.status.value, gatewayBody)
        val localProvider = json.parseToJsonElement(gatewayBody).jsonObject["providers"]?.jsonArray.orEmpty()
            .map { it.jsonObject }
            .first { it["key"]?.jsonPrimitive?.content == "localvllm" }
        val localRow = localProvider["models"]?.jsonArray.orEmpty()
            .map { it.jsonObject }
            .first { it["id"]?.jsonPrimitive?.content == "local-mini" }
        assertEquals(
            10240L,
            localRow["context_window"]?.jsonPrimitive?.longOrNull,
            "advertised ceiling must be capped to vLLM's max_model_len (10240): $localRow",
        )
    }

    private suspend fun assertTurnReply(
        client: HttpClient,
        controlPort: Int,
        doorKey: String,
        model: String,
        expectedText: String,
    ) {
        val reply = turn(client, controlPort, doorKey, model)
        assertEquals(200, reply.status.value, reply.bodyAsText())
        assertTrue(reply.bodyAsText().contains(expectedText))
    }

    private suspend fun turn(client: HttpClient, controlPort: Int, doorKey: String, model: String): HttpResponse =
        client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $doorKey")
            header("content-type", "application/json")
            setBody(
                """{"model":"$model","max_tokens":16,"stream":false,""" +
                    """"messages":[{"role":"user","content":"hi"}]}""",
            )
        }

    private fun buildThrowingAssembly(
        tmp: Path,
        scope: CoroutineScope,
        logs: MutableList<String>,
    ): ServedProviderAssembly {
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        val keyPath = writeKeyFile(tmp)
        val topology = TopologyLoader.parse(
            """
            [providers.broken]
            dialect = "openai-chat"
            base_url = "https://broken.invalid/v1"
            local = false
            auth = { kind = "api-key", file = "$keyPath" }
            [[providers.broken.models]]
            id = "broken-1"
            context_window = 32768

            [providers.healthy]
            dialect = "openai-chat"
            base_url = "https://healthy.invalid/v1"
            local = false
            auth = { kind = "api-key", file = "$keyPath" }
            [[providers.healthy.models]]
            id = "healthy-1"
            context_window = 32768
            """.trimIndent(),
        )
        val config = ConfigService(statePaths, envReader = { null })
        val mgmtKey = MgmtKey(statePaths)
        val signInPlanner = SignInPlanner()
        val inputs = HeadBuildInputs(config, signInPlanner)
        val assembly = ProviderAssembly(statePaths, scope, { logs += it }, { _, _ -> RefreshAttempt.Denied("no") })
        val factory = ManagedHeadFactory(
            statePaths,
            assembly,
            HeadServing(HeadServerFactory(config, mgmtKey, { logs += it })),
            LaunchSpecFactory(topology, signInPlanner, mgmtKey, inputs),
            { logs += it },
            QuotaPollSeams(scope, { logs += it }),
        )
        return ServedProviderAssembly(
            topology = topology,
            buildInputs = inputs,
            managedHeadFactory = factory,
            log = { logs += it },
            windows = FollowedWindows { ctx, provider ->
                if (provider == "broken") error("simulated provider IllegalStateException")
                LiveRosterCatalog(ctx).attached()
            },
        )
    }

    private fun startFakeVllm(
        modelId: String,
        maxModelLen: Long,
        seen: MutableList<String> = mutableListOf(),
    ): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { ex ->
            seen += ex.requestURI.path
            ex.requestBody.use { it.readAllBytes() }
            val body = """{"object":"list","data":[{"id":"$modelId","object":"model","max_model_len":$maxModelLen}]}"""
                .toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/chat/completions") { ex ->
            seen += ex.requestURI.path
            val req = ex.requestBody.use { it.readAllBytes().decodeToString() }
            val streaming = req.contains("\"stream\":true") || req.contains("\"stream\": true")
            val (contentType, text) = if (streaming) {
                "text/event-stream" to (
                    "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1," +
                        "\"model\":\"$modelId\",\"choices\":[{\"index\":0," +
                        "\"delta\":{\"role\":\"assistant\",\"content\":\"vllm-ok\"},\"finish_reason\":null}]}\n\n" +
                        "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1," +
                        "\"model\":\"$modelId\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]," +
                        "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}\n\n" +
                        "data: [DONE]\n\n"
                    )
            } else {
                "application/json" to (
                    """{"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"$modelId",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"vllm-ok"},""" +
                        """"finish_reason":"stop"}],""" +
                        """"usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}"""
                    )
            }
            val body = text.toByteArray()
            ex.responseHeaders.add("Content-Type", contentType)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }
}
