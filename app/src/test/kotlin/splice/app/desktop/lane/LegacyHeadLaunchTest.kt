// Exercises the complete v0.6.4 shipped legacy head command set (including `claudefw` -> `fireworks`) on a
// providers-only topology, asserting each resolves to its provider's pinned gateway model with a deprecation notice.
package splice.app.desktop.lane

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.desktop.setup.DesktopManagedPolicy
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.retired.CommandRetirement
import splice.storage.retired.CommandRetirements
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors

class LegacyHeadLaunchTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `every v0_6_4 shipped legacy head alias resolves to its provider model on providers-only topology`(
        @TempDir tmp: Path,
    ) {
        val controlPort = TestPorts.reserve()
        val (server, pool) = startEmptyModelsServer()
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val client = HttpClient(CIO)
        try {
            runWithDaemon(tmp, controlPort, baseUrl) { mgmt, stateDir ->
                assertAllLegacyAliases(client, controlPort, mgmt)
                assertUnknownLineProtocolError(client, controlPort, mgmt)
                assertRetirementProtocolAndDoorExemption(client, controlPort, mgmt, stateDir)
            }
        } finally {
            client.close()
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun startEmptyModelsServer(): Pair<HttpServer, java.util.concurrent.ExecutorService> {
        val ids = listOf(
            "gpt-6-sol",
            "grok-4.7",
            "meta-llama/llama-4-maverick",
            "accounts/fireworks/models/llama-v3p1-70b-instruct",
            "k3",
            "muse-spark-1.3",
            "deepseek-flash",
            "qwen3:4b",
        )
        val listing = ids.joinToString(",", """{"data":[""", "]}") { """{"id":"$it"}""" }.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool()
        server.executor = pool
        server.createContext("/") { ex ->
            val _ = ex.requestBody.readBytes()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, listing.size.toLong())
            ex.responseBody.use { it.write(listing) }
        }
        server.start()
        return server to pool
    }

    private fun runWithDaemon(tmp: Path, controlPort: Int, baseUrl: String, block: suspend (String, Path) -> Unit) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val fixture = mapOf("XDG_CONFIG_HOME" to tmp.resolve("config").toString(), "E2E_LEGACY_KEY" to "test-key")
        UserHome.within(home) {
            DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
                runBlocking {
                    val statePaths = StatePaths(
                        baseOverride = tmp.resolve("state"),
                        envReader = EnvReader { fixture[it] },
                    )
                    val mgmt = MgmtKey(statePaths).get()
                    val keyFile = tmp.resolve("fixture-key.json").also {
                        Files.writeString(it, """{"api_key":"sk-fixture"}""")
                    }
                    val daemon = Daemon(
                        topology = TopologyLoader.parse(v064ProvidersToml(controlPort, baseUrl, keyFile)),
                        statePaths = statePaths,
                        log = {},
                        refreshCall = { _, _ -> RefreshAttempt.Denied("test") },
                    )
                    daemon.start()
                    try {
                        awaitListening(controlPort)
                        block(mgmt, statePaths.stateDir)
                    } finally {
                        daemon.stop()
                    }
                }
            }
        }
    }

    private suspend fun assertAllLegacyAliases(client: HttpClient, controlPort: Int, mgmt: String) {
        val expectedByAlias = mapOf(
            "claudex" to ("claude-oai--" to "6-sol"),
            "claude-grok" to ("claude-xai--" to "4.7"),
            "claude-openrouter" to ("claude-openrouter--" to "maverick"),
            "claudefw" to ("claude-fireworks--" to "v3p1-70b-instruct"),
            "claude-kimi" to ("claude-moon--" to "k3"),
            "claude-muse" to ("claude-muse--" to "muse-spark-1.3"),
            "claude-deepseek" to ("claude-dseek--" to "flash"),
            "claude-ollama" to ("claude-olla--" to "qw3:4b"),
        )
        for ((alias, expected) in expectedByAlias) {
            val (prefix, modelFragment) = expected
            val res = client.post("http://127.0.0.1:$controlPort/launch/$alias") {
                header(HttpHeaders.Authorization, "Bearer $mgmt")
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, res.status, "alias $alias failed: ${res.bodyAsText()}")
            val body = json.parseToJsonElement(res.bodyAsText()).jsonObject
            val model = body["env"]?.jsonObject?.get("ANTHROPIC_MODEL")?.jsonPrimitive?.content
            val warning = body["warning"]?.jsonPrimitive?.content.orEmpty()
            assertTrue(
                model != null && model.startsWith(prefix) && modelFragment in model,
                "alias $alias expected model $prefix*$modelFragment*, got $model",
            )
            assertTrue("$alias is deprecated" in warning && "claude-splice" in warning, "alias $alias warning=$warning")
        }
    }

    private suspend fun assertUnknownLineProtocolError(client: HttpClient, controlPort: Int, mgmt: String) {
        val miss = client.post("http://127.0.0.1:$controlPort/launch/claude-unknown-nope") {
            header(HttpHeaders.Authorization, "Bearer $mgmt")
            header(HttpHeaders.Accept, "text/x-splice-launch")
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody("{}")
        }
        assertEquals(HttpStatusCode.NotFound, miss.status)
        val missBody = miss.bodyAsText()
        assertTrue(missBody.startsWith("splice-launch-error 1\nE "), missBody)
        assertTrue("claude-unknown-nope" in missBody && "claude-splice" in missBody, missBody)
    }

    private suspend fun assertRetirementProtocolAndDoorExemption(
        client: HttpClient,
        controlPort: Int,
        mgmt: String,
        stateDir: Path,
    ) {
        val retirements = CommandRetirements(stateDir)
        retirements.retire(CommandRetirement("claude-splice", "claude-splice", null, backup = "b1"))
        retirements.retire(CommandRetirement("codex", "claudex", "claude-oai--gpt-6-sol", backup = "b2"))

        // An old pre-0.7 retirement record for `[heads.claude-splice]` never blocks the 0.7+ `claude-splice` door.
        val doorRes = client.post("http://127.0.0.1:$controlPort/launch/claude-splice") {
            header(HttpHeaders.Authorization, "Bearer $mgmt")
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, doorRes.status, doorRes.bodyAsText())

        // A retired custom head answers in `splice-launch-error 1` when requested by `splice-launch`.
        val retiredRes = client.post("http://127.0.0.1:$controlPort/launch/claudex") {
            header(HttpHeaders.Authorization, "Bearer $mgmt")
            header(HttpHeaders.Accept, "text/x-splice-launch")
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Conflict, retiredRes.status)
        assertTrue(retiredRes.bodyAsText().startsWith("splice-launch-error 1\nE "), retiredRes.bodyAsText())
    }

    private data class ProviderRow(
        val key: String,
        val dialect: String,
        val model: String,
        val window: String,
        val auth: String,
    )

    private fun v064ProvidersToml(controlPort: Int, baseUrl: String, keyFile: Path): String {
        val keyPath = keyFile.toString().replace("\\", "/")
        val fileAuth = """{ kind = "api-key", file = "$keyPath" }"""
        val fwModel = "accounts/fireworks/models/llama-v3p1-70b-instruct"
        val rows = listOf(
            ProviderRow("codex", "openai-responses", "gpt-6-sol", "272000", fileAuth),
            ProviderRow("grok", "openai-responses", "grok-4.7", "500000", fileAuth),
            ProviderRow("openrouter", "openai-chat", "meta-llama/llama-4-maverick", "262144", fileAuth),
            ProviderRow("fireworks", "openai-chat", fwModel, "131072", fileAuth),
            ProviderRow("kimi", "openai-chat", "k3", "262144", fileAuth),
            ProviderRow("muse", "openai-responses", "muse-spark-1.3", "1000000", fileAuth),
            ProviderRow("deepseek", "openai-chat", "deepseek-flash", "1000000", fileAuth),
            ProviderRow("ollama", "openai-chat", "qwen3:4b", "32768", fileAuth),
        )
        return buildString {
            appendLine("[daemon]")
            appendLine("control_port = $controlPort")
            appendLine("auto_update = false")
            for (row in rows) {
                appendLine("\n[providers.${row.key}]")
                appendLine("""dialect = "${row.dialect}"""")
                appendLine("""base_url = "$baseUrl"""")
                appendLine("auth = ${row.auth}")
                appendLine("""pinned_model = "${row.model}"""")
                appendLine("[[providers.${row.key}.models]]")
                appendLine("""id = "${row.model}"""")
                appendLine("context_window = ${row.window}")
            }
        }
    }
}
