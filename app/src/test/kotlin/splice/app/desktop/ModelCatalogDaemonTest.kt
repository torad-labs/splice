// The model catalog end to end, on fixture providers: a daemon start publishes one catalog of what the signed-in
// providers publish, writes it to model-catalog.json, and every list the door gives (Claude Desktop's gateway
// discovery at /door/v1/models and at /desktop/v1/models, `splice desktop`, `splice claude`'s picker, /api/models)
// names the same models with the provider's own facts. An edit to a provider shows at the next start.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.desktop.record.DesktopKey
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors

/** An Anthropic Messages provider whose model list is [listing], as its `/v1/models` publishes it. */
private class ListingProvider(@Volatile var listing: String) {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            val _ = ex.requestBody.readBytes()
            val body = if (ex.requestURI.path.endsWith("/v1/models")) listing else "{}"
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

class ModelCatalogDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val claudePort = TestPorts.reserve()
    private val grokPort = TestPorts.reserve()

    private val claude = ListingProvider(
        """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5","created_at":"2025-02-19T00:00:00Z",""" +
            """"capabilities":{"effort":""" +
            """{"low":{"supported":true},"high":{"supported":true},"max":{"supported":true}}}}]}""",
    )
    private val xai = ListingProvider(
        """{"data":[{"id":"grok-4.7","display_name":"Grok 4.7","description":"xAI's flagship","created":1700000000,""" +
            """"aliases":["grok-old"],"supports_reasoning":true,"default_reasoning_level":"high",""" +
            """"extension":{"keep":false},""" +
            """"capabilities":{"reasoning_effort":["low","high"],"pdf_input":{"supported":true}},""" +
            """"thinking":{"type":"effort","always_on":true,"effort_options":[{"id":"low","name":"Low"},""" +
            """{"id":"high","name":"High","badge":{"message":"Provider choice","variant":"neutral"}}]},""" +
            """"runtime":{"default_effort":"high","provider_flag":true}},""" +
            """{"id":"grok-mini","display_name":"Grok Mini"}]}""",
    )

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val mgmt by lazy { MgmtKey(statePaths).get() }
    private val turnKey by lazy { TurnKey(MgmtKey(statePaths)).get() }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private val desktop by lazy { DesktopKey(statePaths.desktopKeyFile, {}).get() }

    @Test
    fun `a start publishes one catalog every list agrees on, and a provider edit shows at the next start`() =
        runBlocking {
            val claudeKey = tmp.resolve("claude.json").also { Files.writeString(it, """{"api_key":"sk-claude-x"}""") }
            val xaiKey = tmp.resolve("xai.json").also { Files.writeString(it, """{"api_key":"xai-fixture-secret"}""") }
            try {
                running(toml(claudeKey, xaiKey, sonnet = false)) { firstStart() }
                // The edits: splice.toml declares a second Claude model, and xAI's list renames its flagship.
                xai.listing = xai.listing.replace("Grok 4.7", "Grok 4.7 Fast")
                running(toml(claudeKey, xaiKey, sonnet = true)) { afterEdits() }
            } finally {
                claude.stop()
                xai.stop()
                client.close()
            }
        }

    private suspend fun firstStart() {
        // head-catalog: Claude Desktop's key reads the rich discovery rows; the terminal's key reads Anthropic's list
        // shape at either path, with the same ids in the same order.
        val discovery = get(desktop, "/desktop/v1/models")
        val rows = discovery.getValue("data").jsonArray.map { it.jsonObject }
        // Desktop and terminal discovery agree on the one canonical model id for every model.
        assertEquals(
            listOf("claude-opus-5-5", "claude-xai--4.7", "claude-xai--mini"),
            rows.map { it.str("id") },
        )
        val listed = get(terminal, "/door/v1/models").getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("claude-opus-5-5", "claude-xai--4.7", "claude-xai--mini"),
            listed.map { it.str("id") },
        )
        assertEquals(rows.map { it.str("display_name") }, listed.map { it.str("display_name") })
        assertEquals(listed, get(terminal, "/desktop/v1/models").getValue("data").jsonArray.map { it.jsonObject })

        // Each list is one body an Anthropic client and an OpenAI client both read, whoever's key asks for it.
        readByBoth(discovery)
        readByBoth(get(terminal, "/door/v1/models"))
        assertEquals(listOf("anthropic", "xai", "xai"), rows.map { it.str("owned_by") })
        assertEquals(rows.map { it.str("owned_by") }, listed.map { it.str("owned_by") })
        // A date a provider published, in either shape, is the model's date in both, in every list the door gives.
        val published = mapOf("claude-opus-5-5" to "2025-02-19T00:00:00Z", "claude-xai--4.7" to "2023-11-14T22:13:20Z")
        for (list in listOf(rows, listed)) {
            published.forEach { (id, stamped) ->
                val row = list.first { it.str("id") == id }
                assertEquals(stamped, row.str("created_at"), "$row")
                assertEquals(Instant.parse(stamped).epochSecond, row.getValue("created").jsonPrimitive.long, "$row")
            }
        }

        providerFacts(rows)
        legacyHeadLists()

        // The file and /api/models are the same snapshot, and the file holds no credential.
        val file = Files.readString(statePaths.modelCatalogFile)
        assertFalse("sk-claude-x" in file || "xai-fixture-secret" in file)
        val kept = json.parseToJsonElement(file).jsonObject.getValue("models")
        assertEquals(kept, get(mgmt, "/api/models").getValue("models"))
        assertEquals(listOf("claude-opus-5-5", "grok-4.7", "grok-mini"), kept.jsonArray.map { it.jsonObject.str("id") })

        // `splice desktop` names Desktop's list; `splice claude`'s picker the same models by their selectors.
        val desktop = get(mgmt, "/api/desktop").getValue("models").jsonArray.map { it.jsonObject }
        assertEquals(rows.map { it.str("display_name") }, desktop.map { it.str("label") })
        assertTrue(desktop.all { splice.core.model.ClientModelNames.kept(it.str("model")) })
        val picker = get(mgmt, "/api/claude").getValue("models").jsonArray.map { it.jsonObject }
        assertEquals(rows.map { it.str("display_name") }, picker.map { it.str("label") })
    }

    /** Legacy heads serve GET /v1/models from the same published catalog, in both list shapes. */
    private suspend fun legacyHeadLists() {
        val grokHead = getAt(grokPort, turnKey, "/v1/models")
        readByBoth(grokHead)
        val grokRows = grokHead.getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("claude-grok--grok-4.7", "claude-grok--grok-mini"), grokRows.map { it.str("id") })
        assertEquals(listOf("xai", "xai"), grokRows.map { it.str("owned_by") })
        val grokRow = grokRows.first { it.str("id") == "claude-grok--grok-4.7" }
        assertEquals("Grok 4.7", grokRow.str("display_name"))
        assertEquals("xAI's flagship", grokRow.str("description"))
        assertEquals("2023-11-14T22:13:20Z", grokRow.str("created_at"))
        assertEquals(1700000000L, grokRow.getValue("created").jsonPrimitive.long)
        assertEquals("high", grokRow.str("max_effort_level"))
        assertNull(grokRow["aliases"], "xAI's own alias is no id splice reads")

        val claudeHead = getAt(claudePort, turnKey, "/v1/models")
        readByBoth(claudeHead)
        val claudeRow = claudeHead.getValue("data").jsonArray.single().jsonObject
        assertEquals("claude-anthropic--claude-opus-5-5", claudeRow.str("id"))
        assertEquals("Claude Opus 5.5", claudeRow.str("display_name"))
        assertEquals("anthropic", claudeRow.str("owned_by"))
        assertEquals("2025-02-19T00:00:00Z", claudeRow.str("created_at"))
        val expectedEpoch = Instant.parse("2025-02-19T00:00:00Z").epochSecond
        assertEquals(expectedEpoch, claudeRow.getValue("created").jsonPrimitive.long)
    }

    /** [list] carries what Anthropic's SDKs read of a model list (`data`, `has_more`, `first_id`, `last_id`, and each
     *  row's `type`, `id`, `display_name` and RFC 3339 `created_at`) and what OpenAI's read (`object: "list"`, and each
     *  row's `object`, `id`, Unix `created` and `owned_by`). */
    private fun readByBoth(list: JsonObject) {
        val rows = list.getValue("data").jsonArray.map { it.jsonObject }
        assertEquals("list", list.str("object"))
        assertEquals(JsonPrimitive(false), list["has_more"])
        assertEquals(rows.first().str("id"), list.str("first_id"))
        assertEquals(rows.last().str("id"), list.str("last_id"))
        rows.forEach { row ->
            assertEquals("model", row.str("type"), "$row")
            assertEquals("model", row.str("object"), "$row")
            assertTrue(row.str("display_name").isNotBlank(), "$row")
            assertTrue(Instant.parse(row.str("created_at")).epochSecond > 0, "$row")
            assertTrue(row.getValue("created").jsonPrimitive.let { !it.isString && it.long > 0 }, "$row")
            assertTrue(row.getValue("owned_by").jsonPrimitive.isString, "$row")
        }
    }

    /** Every provider's own facts, as its discovery row carries them. */
    private fun providerFacts(rows: List<JsonObject>) {
        val opus = rows.first { it.str("id") == "claude-opus-5-5" }
        assertEquals("Claude Opus 5.5", opus.str("display_name"))
        assertEquals("opus", opus.str("anthropic_family_tier"))
        assertEquals("max", opus.str("max_effort_level"))

        // Another lab's model keeps its own selector, description and published reasoning properties.
        val grok = rows.first { it.str("id") == "claude-xai--4.7" }
        assertEquals("Grok 4.7", grok.str("display_name"))
        assertEquals("xAI's flagship", grok.str("description"))
        assertEquals("high", grok.str("max_effort_level"))
        assertNull(grok["behaves_as"])
        assertNull(grok["anthropic_family_tier"])
        assertEquals("true", grok.getValue("supports_reasoning").jsonPrimitive.content)
        assertEquals("false", grok.getValue("extension").jsonObject.getValue("keep").jsonPrimitive.content)
        val capabilities = grok.getValue("capabilities").jsonObject
        assertEquals("true", capabilities.getValue("pdf_input").jsonObject.getValue("supported").jsonPrimitive.content)
        val effort = capabilities.getValue("effort").jsonObject
        assertEquals("true", effort.getValue("supported").jsonPrimitive.content)
        assertEquals("true", effort.getValue("high").jsonObject.getValue("supported").jsonPrimitive.content)
        assertEquals(
            listOf("low", "high"),
            grok.getValue("thinking").jsonObject.getValue("effort_options").jsonArray.map { it.jsonObject.str("id") },
        )
        assertEquals("true", grok.getValue("thinking").jsonObject.getValue("always_on").jsonPrimitive.content)
        assertEquals("true", grok.getValue("runtime").jsonObject.getValue("provider_flag").jsonPrimitive.content)
        assertEquals("high", grok.getValue("runtime").jsonObject.getValue("default_effort").jsonPrimitive.content)

        // A model whose provider says nothing of its reasoning has low to high all the same (Dec 9, 2026; it had no
        // effort until then), and no Claude model to behave as.
        val mini = rows.first { it.str("id") == "claude-xai--mini" }
        assertEquals("high", mini.str("max_effort_level"))
        assertEquals(
            listOf("low", "medium", "high"),
            mini.getValue("thinking").jsonObject.getValue("effort_options").jsonArray.map { it.jsonObject.str("id") },
        )
        assertNull(mini["behaves_as"])
        assertNull(mini["description"])
    }

    /** A start asks every provider before it publishes, so its first answer already holds both edits. */
    private suspend fun afterEdits() {
        val rows = get(desktop, "/desktop/v1/models").getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-xai--4.7", "claude-xai--mini"),
            rows.map { it.str("id") },
        )
        assertEquals("Grok 4.7 Fast", rows.first { it.str("id") == "claude-xai--4.7" }.str("display_name"))
        val file = json.parseToJsonElement(Files.readString(statePaths.modelCatalogFile)).jsonObject
        assertEquals(file.getValue("models"), get(mgmt, "/api/models").getValue("models"))
        val picker = get(mgmt, "/api/claude").getValue("models").jsonArray.map { it.jsonObject.str("label") }
        assertEquals(listOf("Claude Opus 5.5", "Claude Sonnet 5 5", "Grok 4.7 Fast", "Grok Mini"), picker)
        val grokAfter = getAt(grokPort, turnKey, "/v1/models").getValue("data").jsonArray.map { it.jsonObject }
        assertEquals("Grok 4.7 Fast", grokAfter.first { it.str("id") == "claude-grok--grok-4.7" }.str("display_name"))
    }

    /** A daemon started on [toml] over this test's state, [checks] run against it, and stopped. */
    private suspend fun running(toml: String, checks: suspend () -> Unit) {
        val daemon = boot(statePaths, toml)
        try {
            checks()
        } finally {
            daemon.stop()
        }
    }

    private suspend fun boot(statePaths: StatePaths, toml: String): Daemon {
        // Desktop's own app mode is the caller that reads the rich discovery rows, and the door is open to it.
        Files.createDirectories(statePaths.stateDir)
        Files.writeString(statePaths.desktopFile, """{"on":true}""")
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        daemon.start()
        runCatching { awaitListening(controlPort, claudePort, grokPort) }
            .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
        return daemon
    }

    /** [path] on the control port, asked with [key]: the terminal's for the door, the management key for /api. */
    private suspend fun get(key: String, path: String): JsonObject = getAt(controlPort, key, path)

    private suspend fun getAt(port: Int, key: String, path: String): JsonObject {
        val response = client.get("http://127.0.0.1:$port$path") { header("Authorization", "Bearer $key") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun toml(claudeKey: Path, xaiKey: Path, sonnet: Boolean): String = """
        [daemon]
        control_port = $controlPort

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "${claude.baseUrl}"
        auth = { kind = "api-key", file = "${claudeKey.esc()}" }
        [[providers.anthropic.models]]
        id = "claude-opus-5-5"
        context_window = 200000
    """.trimIndent() + (if (sonnet) "\n" + sonnetRow() else "") + "\n" + """
        [providers.xai]
        dialect = "anthropic-passthrough"
        base_url = "${xai.baseUrl}"
        auth = { kind = "api-key", file = "${xaiKey.esc()}" }

        [heads.anthropic]
        provider = "anthropic"
        port = $claudePort
        discovery_prefix = "claude-anthropic--"
        pinned_model = "claude-opus-5-5"
        claude = { command = "claude-anthropic" }

        [heads.grok]
        provider = "xai"
        port = $grokPort
        discovery_prefix = "claude-grok--"
        pinned_model = "grok-4.7"
        claude = { command = "claude-grok" }
    """.trimIndent()

    private fun sonnetRow(): String = """
        [[providers.anthropic.models]]
        id = "claude-sonnet-5-5"
        context_window = 200000
    """.trimIndent()
}

private fun Path.esc() = toString().replace("\\", "/")
