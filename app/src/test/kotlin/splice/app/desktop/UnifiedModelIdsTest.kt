// Unified canonical model IDs across every Splice surface:
// - Desktop inferenceModels, Desktop /desktop/v1/models, terminal /door/v1/models, /api/desktop, and /api/claude
//   all publish one canonical id per model.
// - /door/v1/models and /desktop/v1/models carry deduplicated `aliases` for legacy prefixes, un-shortened readable
//   names, and primary-owned raw backend ids so clients and seatd-pipe resolve every spelling without duplicates.
// - Non-Claude 1M rows (Gemini, DeepSeek) omit `supports1m` by default so Desktop does not append `[1m]`, while
//   Claude 1M rows keep `supports1m` and the door still resolves `<bare id>[1m]` on input for every model.
// - Both SSE `message_start` and non-stream JSON responses echo the canonical id (stripped of `[1m]`), never a
//   legacy prefix or raw backend id.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.provider.ServedProvider
import splice.core.auth.RefreshAttempt
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.testing.TestPorts
import splice.core.usage.QuotaFull
import splice.desktop.DoorAsk
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopOnly
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.ModelDiscovery
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.record.DesktopKey
import splice.desktop.testing.DoorRoutingFixture
import splice.head.GatewayTurn
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** An Anthropic Messages test upstream that records incoming model ids and serves SSE replies. */
private class EchoModelUpstream(private val models: List<String>) {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val json = Json { ignoreUnknownKeys = true }
    val seenModels = CopyOnWriteArrayList<String>()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            val raw = ex.requestBody.readBytes().decodeToString()
            if (ex.requestURI.path.endsWith("/v1/models")) {
                val list = models.joinToString(",", """{"data":[""", "]}") { """{"id":"$it"}""" }.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, list.size.toLong())
                ex.responseBody.use { it.write(list) }
            } else {
                val upstreamModel = json.parseToJsonElement(raw).jsonObject.getValue("model").jsonPrimitive.content
                seenModels.add(upstreamModel)
                val sse = sseReply(upstreamModel).toByteArray()
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.size.toLong())
                ex.responseBody.use { it.write(sse) }
            }
        }
        server.start()
    }

    private fun sseReply(upstreamModel: String): String = buildString {
        append("event: message_start\n")
        append("""data: {"type":"message_start","message":{"id":"msg_up","type":"message","role":"assistant",""")
        append(""""model":"$upstreamModel","content":[],"stop_reason":null,"stop_sequence":null,""")
        append(""""usage":{"input_tokens":5,"output_tokens":0}}}""")
        append("\n\n")
        append("event: content_block_start\n")
        append("""data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        append("\n\n")
        append("event: content_block_delta\n")
        append("""data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""")
        append("\n\n")
        append("event: content_block_stop\n")
        append("""data: {"type":"content_block_stop","index":0}""")
        append("\n\n")
        append("event: message_delta\n")
        append("""data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},""")
        append(""""usage":{"output_tokens":2}}""")
        append("\n\n")
        append("event: message_stop\n")
        append("""data: {"type":"message_stop"}""")
        append("\n\n")
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

internal class UnifiedModelIdsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `non-Claude 1M rows omit supports1m by default while Claude keeps it`() {
        val catalog = DoorCatalog(fixtureLineup())
        val desktopRows = catalog.discovery(surface = ModelDiscovery.DESKTOP)
            .getValue("data").jsonArray.map { it.jsonObject }
        val settingsRows = catalog.inferenceModels(null).map { it.jsonObject }.associateBy { it.str("name") }
        val byId = desktopRows.associateBy { it.str("id") }

        assertEquals(
            listOf(
                "claude-opus-5-5",
                "claude-fable-5-2",
                "claude-oai--6.2-sol",
                "claude-work--oai-6.2-sol",
                "claude-dseek--flash",
                "claude-antigravity--gem-4-neon",
            ),
            desktopRows.map { it.str("id") },
        )
        assertEquals("true", byId.getValue("claude-opus-5-5").str("supports_1m"))
        assertEquals("true", settingsRows.getValue("claude-opus-5-5").str("supports1m"))
        assertEquals("true", byId.getValue("claude-fable-5-2").str("supports_1m"))
        assertEquals("false", byId.getValue("claude-dseek--flash").str("supports_1m"))
        assertNull(settingsRows.getValue("claude-dseek--flash")["supports1m"])
        assertEquals("1048576", byId.getValue("claude-dseek--flash").str("max_input_tokens"))
        assertEquals("false", byId.getValue("claude-antigravity--gem-4-neon").str("supports_1m"))
        assertNull(settingsRows.getValue("claude-antigravity--gem-4-neon")["supports1m"])
        assertEquals("1048576", byId.getValue("claude-antigravity--gem-4-neon").str("max_input_tokens"))
    }

    @Test
    fun `discovery aliases cover legacy prefixes and primary raw ids with zero collisions`() {
        val byId = DoorCatalog(fixtureLineup()).discovery(surface = ModelDiscovery.DESKTOP)
            .getValue("data").jsonArray.map { it.jsonObject }.associateBy { it.str("id") }

        val opusAliases = byId.getValue("claude-opus-5-5").aliases()
        assertTrue("claude--claude-opus-5-5" in opusAliases, "$opusAliases")
        assertTrue("claude-anthropic--claude-opus-5-5" in opusAliases, "$opusAliases")

        val solAliases = byId.getValue("claude-oai--6.2-sol").aliases()
        assertTrue("claude-codex--gpt-6.2-sol" in solAliases, "$solAliases")
        assertTrue("gpt-6.2-sol" in solAliases, "$solAliases")

        val workSolAliases = byId.getValue("claude-work--oai-6.2-sol").aliases()
        assertFalse("gpt-6.2-sol" in workSolAliases, "secondary provider must not claim duplicate raw alias")

        val neonAliases = byId.getValue("claude-antigravity--gem-4-neon").aliases()
        assertTrue("claude-antigravity--gemini-4-neon" in neonAliases, "$neonAliases")
        assertTrue("gemini-4-neon" in neonAliases, "$neonAliases")

        val canonicalIds = byId.keys
        val seenAliases = HashSet<String>()
        for ((id, row) in byId) {
            for (alias in row.aliases()) {
                assertFalse(alias in canonicalIds, "$alias collides with canonical id on $id")
                assertTrue(seenAliases.add(alias), "duplicate alias $alias across rows")
            }
        }
    }

    @Test
    fun `lineup and routing resolve 1m suffixes, legacy prefixes, and raw backend ids`() {
        val lineup = fixtureLineup()
        assertEquals("gpt-6.2-sol", lineup.find("claude-oai--6.2-sol[1m]")?.second?.upstream)
        assertEquals("gpt-6.2-sol", lineup.find("claude-codex--gpt-6.2-sol")?.second?.upstream)
        assertEquals("gpt-6.2-sol", lineup.find("gpt-6.2-sol")?.second?.upstream)
        assertEquals("deepseek-flash", lineup.find("claude-dseek--flash[1m]")?.second?.upstream)
        assertEquals("deepseek-flash", lineup.find("deepseek-flash")?.second?.upstream)
        assertEquals("claude-opus-5-5", lineup.findAny("claude--claude-opus-5-5")?.second?.upstream)
        assertEquals("claude-opus-5-5", lineup.findAny("claude-anthropic--claude-opus-5-5")?.second?.upstream)
        assertEquals("claude-opus-5-5", lineup.findAny("claude-opus-5-5[1m]")?.second?.upstream)
        assertEquals("gemini-4-neon", lineup.findDesktopOnly("claude-antigravity--gem-4-neon[1m]")?.second?.upstream)
        assertEquals("gemini-4-neon", lineup.findDesktopOnly("gemini-4-neon")?.second?.upstream)

        val routing = DoorRoutingFixture()
        val routedSol = routing.of(lineup, doorAsk("claude-oai--6.2-sol[1m]"), null, named = true)
        assertEquals("codex" to "gpt-6.2-sol", routedSol?.let { it.provider.key to it.upstream })
        assertEquals("claude-oai--6.2-sol", routedSol?.canonicalId)

        val routedFlash = routing.of(lineup, doorAsk("deepseek-flash"), null, named = true)
        assertEquals("deepseek" to "deepseek-flash", routedFlash?.let { it.provider.key to it.upstream })
        assertEquals("claude-dseek--flash", routedFlash?.canonicalId)
    }

    @Test
    fun `door responses, discovery, and desktop state unify canonical model ids end to end`() = runBlocking {
        val controlPort = TestPorts.reserve()
        val claudePort = TestPorts.reserve()
        val codexPort = TestPorts.reserve()
        val claudeUpstream = EchoModelUpstream(listOf("claude-opus-5-5"))
        val codexUpstream = EchoModelUpstream(listOf("gpt-6.2-sol"))
        val client = HttpClient(CIO)
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        Files.createDirectories(statePaths.stateDir)
        Files.writeString(statePaths.desktopFile, """{"on":true,"default_model":"claude-codex--gpt-6.2-sol"}""")
        val daemon = Daemon(
            topology = TopologyLoader.parse(
                daemonToml(controlPort, claudePort, codexPort, claudeUpstream.baseUrl, codexUpstream.baseUrl),
            ),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        daemon.start()
        try {
            awaitListening(controlPort, claudePort, codexPort)
            verifyEndToEnd(client, "http://127.0.0.1:$controlPort", statePaths, claudeUpstream, codexUpstream)
        } finally {
            daemon.stop()
            claudeUpstream.stop()
            codexUpstream.stop()
            client.close()
        }
    }

    private suspend fun verifyEndToEnd(
        client: HttpClient,
        base: String,
        statePaths: StatePaths,
        claudeUpstream: EchoModelUpstream,
        codexUpstream: EchoModelUpstream,
    ) {
        val mgmt = MgmtKey(statePaths).get()
        val terminal = FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
        val desktop = DesktopKey(statePaths.desktopKeyFile, {}).get()

        val desktopModels = getJson(client, "$base/desktop/v1/models", desktop)
            .getValue("data").jsonArray.map { it.jsonObject }
        val terminalModels = getJson(client, "$base/door/v1/models", terminal)
            .getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("claude-opus-5-5", "claude-oai--6.2-sol"), desktopModels.map { it.str("id") })
        assertEquals(listOf("claude-opus-5-5", "claude-oai--6.2-sol"), terminalModels.map { it.str("id") })

        val solRow = terminalModels.first { it.str("id") == "claude-oai--6.2-sol" }
        assertTrue("claude-codex--gpt-6.2-sol" in solRow.aliases(), solRow.toString())
        assertTrue("gpt-6.2-sol" in solRow.aliases(), solRow.toString())

        val desktopState = getJson(client, "$base/api/desktop", mgmt)
        assertEquals("claude-oai--6.2-sol", desktopState.str("default_model"))
        assertEquals(
            listOf("claude-opus-5-5", "claude-oai--6.2-sol"),
            desktopState.getValue("models").jsonArray.map { it.jsonObject.str("model") },
        )

        val spellings = listOf(
            "claude-oai--6.2-sol",
            "claude-codex--gpt-6.2-sol",
            "gpt-6.2-sol",
            "claude-oai--6.2-sol[1m]",
        )
        for (asked in spellings) {
            assertEquals("claude-oai--6.2-sol", postStreamModel(client, "$base/door/v1/messages", terminal, asked))
            assertEquals("claude-oai--6.2-sol", postCollectedModel(client, "$base/door/v1/messages", terminal, asked))
        }
        assertEquals(List(spellings.size * 2) { "gpt-6.2-sol" }, codexUpstream.seenModels.toList())

        for (asked in listOf("claude-opus-5-5", "claude--claude-opus-5-5", "claude-opus-5-5[1m]")) {
            assertEquals("claude-opus-5-5", postStreamModel(client, "$base/door/v1/messages", desktop, asked))
            assertEquals("claude-opus-5-5", postCollectedModel(client, "$base/door/v1/messages", desktop, asked))
        }
        assertEquals(List(6) { "claude-opus-5-5" }, claudeUpstream.seenModels.toList())
    }

    private fun fixtureLineup(): DesktopLineup {
        val opus = ModelEntry("claude-opus-5-5", "Claude Opus 5.5", contextWindow = 1_000_000)
        val fable = ModelEntry("claude-fable-5-2", "Claude Fable 5.2", contextWindow = 1_000_000)
        val sol = ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 400_000)
        val flash = ModelEntry("deepseek-flash", "DeepSeek Flash", contextWindow = 1_048_576)
        val neon = ModelEntry("gemini-4-neon", "Gemini 4 Neon", contextWindow = 1_048_576)
        val lineup = DesktopLineup(
            providers = listOf(
                fakeProvider("claude", "claude--", listOf(opus, fable)),
                fakeProvider("codex", "claude-codex--", listOf(sol)),
                fakeProvider("work", "claude-work--", listOf(sol)),
                fakeProvider("deepseek", "claude-deepseek--", listOf(flash)),
            ),
            models = listOf(
                doorModel("claude", "claude--", "claude-opus-5-5"),
                doorModel("claude", "claude--", "claude-fable-5-2"),
                doorModel("codex", "claude-codex--", "gpt-6.2-sol"),
                doorModel("work", "claude-work--", "gpt-6.2-sol"),
                doorModel("deepseek", "claude-deepseek--", "deepseek-flash"),
            ),
            leftOut = emptyList(),
            aliases = SelectorAliases(listOf("claude", "codex", "work", "deepseek", "antigravity")),
            exclusive = DesktopOnly(
                providers = listOf(fakeProvider("antigravity", "claude-antigravity--", listOf(neon))),
                models = listOf(doorModel("antigravity", "claude-antigravity--", "gemini-4-neon")),
            ),
        )
        val published = PublishedCatalog(CatalogFile(tmp.resolve("catalog.json"), {}), Unconfined)
        runBlocking { published.publish(lineup) }
        return lineup.copy(catalog = published.current)
    }

    private fun daemonToml(
        controlPort: Int,
        claudePort: Int,
        codexPort: Int,
        claudeBase: String,
        codexBase: String,
    ): String {
        val claudeKey = tmp.resolve("claude.json").also { Files.writeString(it, """{"api_key":"sk-claude"}""") }
        val codexKey = tmp.resolve("codex.json").also { Files.writeString(it, """{"api_key":"sk-codex"}""") }
        return """
            [daemon]
            control_port = $controlPort

            [providers.anthropic]
            dialect = "anthropic-passthrough"
            base_url = "$claudeBase"
            auth = { kind = "api-key", file = "${claudeKey.esc()}" }
            [[providers.anthropic.models]]
            id = "claude-opus-5-5"
            context_window = 1000000

            [providers.codex]
            dialect = "anthropic-passthrough"
            base_url = "$codexBase"
            auth = { kind = "api-key", file = "${codexKey.esc()}" }
            [[providers.codex.models]]
            id = "gpt-6.2-sol"
            context_window = 400000

            [heads.anthropic]
            provider = "anthropic"
            port = $claudePort
            discovery_prefix = "claude-anthropic--"
            pinned_model = "claude-opus-5-5"
            claude = { command = "claude-anthropic" }

            [heads.codex]
            provider = "codex"
            port = $codexPort
            discovery_prefix = "claude-codex--"
            pinned_model = "gpt-6.2-sol"
            claude = { command = "claudex" }
        """.trimIndent()
    }

    private suspend fun getJson(client: HttpClient, url: String, key: String): JsonObject {
        val response = client.get(url) { header("Authorization", "Bearer $key") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject
    }

    private suspend fun postStreamModel(client: HttpClient, url: String, key: String, model: String): String {
        val response = client.post(url) {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("anthropic-version", "2023-06-01")
            setBody(
                """{"model":"$model","max_tokens":16,"stream":true,""" +
                    """"messages":[{"role":"user","content":"hi"}]}""",
            )
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val startLine = body.lineSequence().first { it.startsWith("data:") && "\"message_start\"" in it }
        val payload = json.parseToJsonElement(startLine.removePrefix("data:").trim()).jsonObject
        return payload.getValue("message").jsonObject.str("model")
    }

    private suspend fun postCollectedModel(client: HttpClient, url: String, key: String, model: String): String {
        val response = client.post(url) {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("anthropic-version", "2023-06-01")
            setBody(
                """{"model":"$model","max_tokens":16,"stream":false,""" +
                    """"messages":[{"role":"user","content":"hi"}]}""",
            )
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject.str("model")
    }

    private fun fakeProvider(key: String, prefix: String, rows: List<ModelEntry>): ServedProvider =
        UnifiedFakeProvider(key, ModelCatalog(prefix, rows, defaultContextWindow = 200_000))

    private fun doorModel(provider: String, prefix: String, upstream: String): DoorModel =
        DoorModel("$prefix$upstream", upstream, provider, upstream)

    private fun doorAsk(model: String): DoorAsk = DoorAsk(
        buildJsonObject { put("model", model) },
        model,
        session = "sess-unified",
    )

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.aliases(): List<String> =
        this["aliases"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
}

private class UnifiedFakeProvider(
    override val key: String,
    override val catalog: ModelCatalog,
) : ServedProvider {
    override val usesLogin: Boolean = true
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String = catalog.models.first().id
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 0
    override val requestReadTimeoutMs: Long = 0

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("unit test serves no turn")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("unit test counts no turn")
}

private fun Path.esc() = toString().replace("\\", "/")
