// NEW: V4-133 — the six new console routes, THROUGH A REAL ControlServer over HTTP with the mgmt
// key, so a route registered outside the guard or under the wrong path fails here rather than in
// production (the same rig CompactionInstructionsRouteTest/TopologyRoutesTest use). One shared
// server for all four features: budgets, alerts (+ test send), capture, and playground.
package splice.app.control.api.usage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlServer
import splice.app.control.StandInHead
import splice.app.control.awaitPort
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.app.control.managedStandIn
import splice.core.model.ModelEntry
import splice.core.testing.TestPorts
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.diagnostics.playground.PlaygroundProbe
import splice.diagnostics.testing.PlaygroundFixture
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyWriter
import splice.usage.alerts.AlertStore
import splice.usage.budgets.BudgetStore
import java.nio.file.Files
import java.nio.file.Path
import io.ktor.server.routing.post as serverPost

private const val TIMEOUT_MS = 10_000L
private const val POLL_MS = 25L
private const val HEAD_KEY = "claude"
private const val TRACED_HEAD = "local"
private val TRACED_TOML = """
    [providers.local]
    dialect = "openai-chat"
    base_url = "http://127.0.0.1:3105/v1"
    auth = { kind = "api-key", env = "LOCAL_API_KEY" }
    [[providers.local.models]]
    id = "m"
    label = "M"
    context_window = 200000
    [providers.local.overrides]
    trace = "true"

    [heads.local]
    provider = "local"
    port = 3102
    discovery_prefix = "claude-local--"
    pinned_model = "m"
""".trimIndent() + "\n"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsoleV4133RoutesTest {

    // The server binds port 0 and reports what it got: no leased port can be taken before the bind.
    private val port: Int get() = control.listeningPort
    private val url: String get() = "http://127.0.0.1:$port"
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var control: ControlServer
    private lateinit var key: String

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        val paths = StatePaths(baseOverride = tempDir.resolve("state"))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        control = controlServerFor(
            port = 0,
            heads = mapOf(HEAD_KEY to managedStandIn(StandInHead(HEAD_KEY))),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    // ---- budgets ---------------------------------------------------------------------------

    @Test
    fun `an unwired budget store answers a named 503, never an empty list`() = runBlocking {
        control.awaitPort()
        control.fixture.budgets = null
        val response = req { get("$url/api/budgets") { auth() } }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("no budget store"), response.bodyAsText())
    }

    @Test
    fun `a PUT with no action fills the Knob default, and GET reports what was saved`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        control.awaitPort()
        control.fixture.budgets = BudgetStore(tempDir.resolve("budgets.json"))
        val put = req {
            put("$url/api/budgets") {
                auth()
                contentType(ContentType.Application.Json)
                setBody("""{"budgets":[{"head":"claude","daily_usd":5.0}]}""")
            }
        }
        assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
        val saved = json.parseToJsonElement(put.bodyAsText()).jsonObject["budgets"]!!.jsonArray.single().jsonObject
        assertEquals("warn", saved["action"]!!.jsonPrimitive.content, "the Knob-backed default fills a bare row")

        val get = req { get("$url/api/budgets") { auth() } }
        assertEquals(put.bodyAsText(), get.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, req { get("$url/api/budgets") }.status, "the read is guarded")
    }

    @Test
    fun `a refused budget write is a 400 naming why, and unauthorized is 401`(@TempDir tempDir: Path) = runBlocking {
        control.awaitPort()
        control.fixture.budgets = BudgetStore(tempDir.resolve("budgets.json"))
        val bad = req {
            put("$url/api/budgets") {
                auth()
                contentType(ContentType.Application.Json)
                setBody("""{"budgets":[{"head":"claude","action":"yell"}]}""")
            }
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue(bad.bodyAsText().contains("The action must be warn or block, not 'yell'."), bad.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, req { put("$url/api/budgets") { setBody("{}") } }.status)
    }

    // ---- alerts + test send ------------------------------------------------------------------

    @Test
    fun `an unwired alert store answers a named 503`() = runBlocking {
        control.awaitPort()
        control.fixture.alerts = null
        val response = req { get("$url/api/alerts") { auth() } }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("no alert store"), response.bodyAsText())
    }

    @Test
    fun `alerts round-trip, and a bad webhook_url is refused with the reason`(@TempDir tempDir: Path) = runBlocking {
        control.awaitPort()
        control.fixture.alerts = AlertStore(tempDir.resolve("alerts.json"))
        val put = req {
            put("$url/api/alerts") {
                auth()
                contentType(ContentType.Application.Json)
                setBody("""{"desktop":true,"webhook_url":"https://hooks.example/x"}""")
            }
        }
        assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
        val get = req { get("$url/api/alerts") { auth() } }
        assertEquals(put.bodyAsText(), get.bodyAsText())

        val bad = req {
            put("$url/api/alerts") {
                auth()
                contentType(ContentType.Application.Json)
                setBody("""{"desktop":false,"webhook_url":"ftp://nope"}""")
            }
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue(bad.bodyAsText().contains("The webhook URL must start with https:// or http://."), bad.bodyAsText())
        assertTrue("ftp://nope" !in bad.bodyAsText(), "a refused webhook URL is never echoed: ${bad.bodyAsText()}")
    }

    @Test
    fun `test send with no saved webhook is a 409, and a real send reaches a real socket`(
        @TempDir tempDir: Path,
    ) = runBlocking {
        control.awaitPort()
        val store = AlertStore(tempDir.resolve("alerts.json"))
        control.fixture.alerts = store

        val noHook = req { post("$url/api/alerts/test") { auth() } }
        assertEquals(HttpStatusCode.Conflict, noHook.status)
        assertTrue(noHook.bodyAsText().contains("Save a webhook URL before sending a test."), noHook.bodyAsText())

        var received: String? = null
        val hookServer = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            routing {
                serverPost("/hook") {
                    received = call.receiveText()
                    call.respondText("ok")
                }
            }
        }
        hookServer.start(wait = false)
        // Port 0: Netty binds an OS-assigned port and publishes it here, so no leased port can be
        // taken between choosing it and binding it.
        val hookPort = hookServer.engine.resolvedConnectors().single().port
        try {
            withTimeout(TIMEOUT_MS) {
                while (!TestPorts.listening(hookPort)) delay(POLL_MS)
            }
            store.replace(store.settings().copy(webhookUrl = "http://127.0.0.1:$hookPort/hook"))
            val sent = req { post("$url/api/alerts/test") { auth() } }
            assertEquals(HttpStatusCode.OK, sent.status, sent.bodyAsText())
            assertTrue(json.parseToJsonElement(sent.bodyAsText()).jsonObject["ok"]!!.jsonPrimitive.boolean)
            val gotIt = received?.contains("splice test alert") == true
            assertTrue(gotIt, "the fixture endpoint received the ping: $received")
        } finally {
            hookServer.stop(50, 200)
        }
    }

    // ---- capture ------------------------------------------------------------------------------

    @Test
    fun `capture GET reports the effective trace defaults for a known head, and 400s an unknown one`() =
        runBlocking {
            control.awaitPort()
            val known = req { get("$url/api/heads/$HEAD_KEY/capture") { auth() } }
            assertEquals(HttpStatusCode.OK, known.status, known.bodyAsText())
            val body = json.parseToJsonElement(known.bodyAsText()).jsonObject
            assertTrue(body["enabled"]!!.jsonPrimitive.boolean, "trace is on by default")
            assertFalse(body["restart_required"]!!.jsonPrimitive.boolean, "the switch applies to the next request")

            val unknown = req { get("$url/api/heads/no-such-head/capture") { auth() } }
            assertEquals(HttpStatusCode.BadRequest, unknown.status, "unknown head is 400, never 404")
            assertTrue(unknown.bodyAsText().contains("no-such-head"), unknown.bodyAsText())
        }

    @Test
    fun `capture PUT is a named 503 when no topology writer is wired`() = runBlocking {
        control.awaitPort()
        control.fixture.topology = null
        val response = req {
            put("$url/api/heads/$HEAD_KEY/capture") {
                auth()
                contentType(ContentType.Application.Json)
                setBody("""{"enabled":true}""")
            }
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("topology writer"), response.bodyAsText())
    }

    // The trace knob is already ON, in the PROVIDER's overrides (the table the turn path reads), in both the starting
    // text and the topology the fake parser maps it to, so the requested edit is a no-op at the canonical-tree level: TomlPatch composes back to
    // the SAME bytes, taking write()'s "nothing moved" fast path (TopologyWriteResult.Written(null))
    // instead of needing this test to predict TomlPatch's own ADDED-key text — that algorithm is
    // TopologyWriterTest's and TopologyWriterRoundTripTest's job, not CaptureRoutes'. This still
    // proves the WHOLE wired path — decode current, build the overrides map, call the real writer —
    // reaches a 200, which is what CaptureRoutes itself is answerable for.
    @Test
    fun `a wired capture PUT decodes the topology, builds the overrides map, and lands a real write`(
        @TempDir tmp: Path,
    ) =
        runBlocking {
            control.awaitPort()
            val captureFile = "[providers.p]\ndialect = \"anthropic-passthrough\"\n" +
                "base_url = \"https://api.example.com\"\nauth = { kind = \"api-key\", env = \"P_KEY\" }\n" +
                "overrides = { trace = \"true\" }\n\n[heads.$HEAD_KEY]\nprovider = \"p\"\nport = 9001\n"
            val captureTopology = Topology(
                providers = mapOf(
                    "p" to ProviderConfig(
                        Dialect.ANTHROPIC_PASSTHROUGH,
                        "https://api.example.com",
                        AuthConfig("api-key", env = "P_KEY"),
                        models = listOf(ModelEntry("m1", contextWindow = 128_000L)),
                        overrides = mapOf("trace" to "true"),
                    ),
                ),
                heads = mapOf(HEAD_KEY to HeadConfig("p", 9001, "$HEAD_KEY/", "m1")),
            )
            val file = tmp.resolve("splice.toml").also { Files.writeString(it, captureFile) }
            control.fixture.topology = TopologyWriter(
                file,
                tmp.resolve("backups"),
                TopologyParse { text ->
                    require(text == captureFile) { "unexpected: $text" }
                    captureTopology
                },
            )

            val response = req {
                put("$url/api/heads/$HEAD_KEY/capture") {
                    auth()
                    contentType(ContentType.Application.Json)
                    setBody("""{"enabled":true}""")
                }
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(json.parseToJsonElement(response.bodyAsText()).jsonObject["enabled"]!!.jsonPrimitive.boolean)
            assertEquals(captureFile, Files.readString(file), "an idempotent edit leaves the file byte-identical")
        }

    /** The switch as the console moves it, on a splice.toml the real loader reads: what it answers, what the file holds
     *  for the next boot, and what a later read says all change together. It runs on a server of its own, whose
     *  configuration the shared server's tests never see. */
    @Test
    fun `turning capture off is written to the provider and read back as off`(@TempDir tmp: Path) = runBlocking {
        val file = tmp.resolve("splice.toml").also { Files.writeString(it, TRACED_TOML) }
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val switched = controlServerFor(
            port = 0,
            heads = mapOf(TRACED_HEAD to managedStandIn(StandInHead(TRACED_HEAD))),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        switched.fixture.topology = TopologyWriter(file, tmp.resolve("backups"), TopologyParse(TopologyLoader::parse))
        switched.start()
        try {
            switched.awaitPort()
            val capture = "http://127.0.0.1:${switched.listeningPort}/api/heads/$TRACED_HEAD/capture"
            val put = req {
                put(capture) {
                    header("Authorization", "Bearer ${mgmt.get()}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"enabled":false}""")
                }
            }
            assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
            assertFalse(json.parseToJsonElement(put.bodyAsText()).jsonObject["enabled"]!!.jsonPrimitive.boolean)
            val saved = TopologyLoader.parse(Files.readString(file)).providers.getValue(TRACED_HEAD)
            assertEquals("false", saved.overrides["trace"], "the next boot reads it off")
            val get = req { get(capture) { header("Authorization", "Bearer ${mgmt.get()}") } }
            assertFalse(json.parseToJsonElement(get.bodyAsText()).jsonObject["enabled"]!!.jsonPrimitive.boolean)
        } finally {
            switched.stop()
        }
    }

    // ---- playground ----------------------------------------------------------------------------

    @Test
    fun `playground is a named 503 when no probe is wired`() = runBlocking {
        control.awaitPort()
        control.fixture.playground = null
        val unwired = req { post("$url/api/playground") { playgroundBody(HEAD_KEY, "hi") } }
        assertEquals(HttpStatusCode.ServiceUnavailable, unwired.status)
    }

    @Test
    fun `playground is 400 on an unknown head, and on a blank prompt before the probe ever runs`() = runBlocking {
        control.awaitPort()
        control.fixture.playground = echoProbe()
        val unknownHead = req { post("$url/api/playground") { playgroundBody("no-such-head", "hi") } }
        assertEquals(HttpStatusCode.BadRequest, unknownHead.status)
        val blank = req { post("$url/api/playground") { playgroundBody(HEAD_KEY, "") } }
        assertEquals(HttpStatusCode.BadRequest, blank.status)
    }

    @Test
    fun `playground maps a successful probe result to 200, and a probe failure to 502`() = runBlocking {
        control.awaitPort()
        control.fixture.playground = echoProbe()
        val ok = req { post("$url/api/playground") { playgroundBody(HEAD_KEY, "hello") } }
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        val okBody = json.parseToJsonElement(ok.bodyAsText()).jsonObject
        assertEquals("hello", okBody["request"]!!.jsonObject["prompt"]!!.jsonPrimitive.content)
        assertEquals("echo: hello", okBody["response"]!!.jsonObject["text"]!!.jsonPrimitive.content)

        val failed = req { post("$url/api/playground") { playgroundBody(HEAD_KEY, "fail") } }
        assertEquals(HttpStatusCode.BadGateway, failed.status)
        assertTrue(failed.bodyAsText().contains("upstream rejected it"), failed.bodyAsText())
    }

    /** V4-444: the Playground runs a model the operator picks; a body that names none runs the head's pinned model. */
    @Test
    fun `playground hands the probe the model the body names, and none for none or a blank one`() = runBlocking {
        control.fixture.playground = echoProbe()
        suspend fun modelOf(model: String?): String {
            val reply = req { post("$url/api/playground") { playgroundBody(HEAD_KEY, "hello", model) } }
            assertEquals(HttpStatusCode.OK, reply.status)
            val request = Json.parseToJsonElement(reply.bodyAsText()).jsonObject["request"]!!.jsonObject
            return request["model"]!!.jsonPrimitive.content
        }
        assertEquals("gpt-6-luna", modelOf("gpt-6-luna"))
        assertEquals("pinned", modelOf(null))
        assertEquals("pinned", modelOf(" "))
    }

    // ---- shared rig ----------------------------------------------------------------------------

    /** A fake probe: "fail" answers a named failure, anything else echoes the prompt back. */
    private fun echoProbe() = PlaygroundProbe { _, prompt, model ->
        if (prompt == "fail") {
            PlaygroundFixture.rejected("upstream rejected it")
        } else {
            val request = buildJsonObject {
                put("prompt", prompt)
                put("model", model ?: "pinned")
            }
            val response = buildJsonObject { put("text", "echo: $prompt") }
            PlaygroundFixture.echoed(request, response)
        }
    }

    private fun HttpRequestBuilder.playgroundBody(head: String, prompt: String, model: String? = null) {
        auth()
        contentType(ContentType.Application.Json)
        val named = model?.let { ""","model":"$it"""" }.orEmpty()
        setBody("""{"head":"$head","prompt":"$prompt"$named}""")
    }

    private suspend fun req(request: suspend HttpClient.() -> HttpResponse): HttpResponse =
        withTimeout(TIMEOUT_MS) { request(client) }

    private fun HttpRequestBuilder.auth() {
        header("Authorization", "Bearer $key")
    }
}
