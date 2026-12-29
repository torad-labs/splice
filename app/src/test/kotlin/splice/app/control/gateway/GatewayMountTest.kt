// End-to-end HTTP tests for `GET /api/gateway`, `PATCH /api/gateway/models`, and `PATCH /api/gateway/defaults`,
// alongside live `GET /door/v1/models` and `DoorRoutingFixture` verification:
// - Default serves the newest model in each family plus explicitly configured models.
// - Switching a provider to `latest` or `custom` updates `GET /door/v1/models` live with zero restart.
// - In-flight routing (`DoorRoutingFixture`) still resolves hidden models so active sessions never break.
// - Gateway defaults update terminal/Desktop starting models and live ConfigService knobs cleanly.
package splice.app.control.gateway

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ClaudeLink
import splice.app.control.ControlAuth
import splice.app.control.DaemonWrap
import splice.app.control.DesktopRoutes
import splice.app.control.FixturePorts
import splice.app.desktop.DaemonDesktop
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.ManagedFile
import splice.client.ManagedReading
import splice.client.desktop.DesktopAppConfig
import splice.core.model.DiscoveredModel
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.DoorAsk
import splice.desktop.ProviderLogin
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.testing.DesktopFixtures
import splice.desktop.testing.DoorRoutingFixture
import splice.head.GatewayTurn
import splice.models.catalog.CatalogBuild
import splice.models.catalog.CatalogSource
import splice.models.catalog.GatewayModelPolicy
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.setup.capability.WrapperSettings
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class GatewayMountTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, *>
    private lateinit var baseUrl: String
    private lateinit var mgmtKey: String
    private lateinit var terminalKey: String
    private lateinit var daemon: DaemonDesktop
    private lateinit var config: ConfigService

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("config").toString())
        val env = EnvReader { vars[it] }
        val paths = StatePaths(baseOverride = tmp.resolve("state"), envReader = env, homeDir = home)
        val keys = MgmtKey(paths)
        mgmtKey = keys.get()
        config = ConfigService(paths, envReader = env, log = {})
        val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList())
        daemon = DaemonDesktop(Topology(), paths, log = {}, library = library)
        runBlocking {
            daemon.open(
                providers = ServingProviders { stubProviders() },
                desktopOnly = ServingProviders { emptyList() },
                controlPort = 3096,
                rosters = ModelRosters(paths, LogSink {}, EndpointModels(env)),
                poolRosters = PoolCatalogRosters(emptyMap()) { null },
            )
            daemon.opened?.claude?.toDoor(null)
        }
        terminalKey = daemon.opened?.claude?.key?.get().orEmpty()
        val ports = FixturePorts().also { it.desktop = daemon }
        val guard = ControlAuth(keys, log = {}).guard()
        val gatewayMount = GatewayMount(ports, guard, config, GatewayDesktopSource { daemon })
        val desktopRoutes = DesktopRoutes(ports, guard, ClaudeLink(DaemonWrap { null }))
        server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                gatewayMount.register(this)
                desktopRoutes.register(this)
            }
        }.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        baseUrl = "http://127.0.0.1:$port"
    }

    private fun stubProviders(): List<ServedProvider> = listOf(
        StubServedProvider(
            key = "claude",
            authKind = "client",
            usesLogin = true,
            forwardsClientAuth = true,
            models = listOf(
                ModelEntry("claude-opus-5-5", "Claude Opus 5.5", contextWindow = 200_000),
                ModelEntry("claude-opus-4-6", "Claude Opus 4.6", contextWindow = 200_000),
                ModelEntry("claude-sonnet-5-5", "Claude Sonnet 5.5", contextWindow = 200_000),
            ),
        ),
        StubServedProvider(
            key = "codex",
            authKind = "chatgpt-oauth",
            usesLogin = true,
            forwardsClientAuth = false,
            models = listOf(
                ModelEntry("gpt-6.2", "GPT-6.2", contextWindow = 400_000),
                ModelEntry("gpt-6.1", "GPT-6.1", contextWindow = 400_000),
                ModelEntry("gpt-6.2-codex", "GPT-6.2 Codex", contextWindow = 400_000),
            ),
        ),
    )

    @BeforeEach
    fun resetPolicy() {
        daemon.modelPolicies.update { GatewayModelPolicy() }
    }

    @AfterAll
    fun tearDown() {
        server.stop(100, 500)
        client.close()
    }

    @Test
    fun `gateway routes require management key and return no-store`() = runBlocking {
        assertEquals(HttpStatusCode.Unauthorized, client.get("$baseUrl/api/gateway").status)
        val bareModels = client.patch("$baseUrl/api/gateway/models") {
            contentType(ContentType.Application.Json)
            setBody("""{"preset":"latest"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, bareModels.status)
        val bareDefaults = client.patch("$baseUrl/api/gateway/defaults") {
            contentType(ContentType.Application.Json)
            setBody("""{"replay_reasoning":false}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, bareDefaults.status)

        val ok = getGateway()
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("no-store", ok.headers["Cache-Control"])
    }

    @Test
    fun `default serves latest per family and mode switches update door live without breaking routing`() =
        runBlocking {
            val initial = jsonObj(getGateway())
            assertEquals(6, initial.getValue("total_discovered_models").jsonPrimitive.content.toInt())
            assertEquals(4, initial.getValue("total_served_models").jsonPrimitive.content.toInt())
            val defaultIds = doorModelIds()
            assertEquals(4, defaultIds.size)
            assertTrue("claude-opus-5-5" in defaultIds)
            assertTrue("claude-sonnet-5-5" in defaultIds)
            assertTrue("claude-oai--6.2" in defaultIds)
            assertTrue("claude-oai--6.2-oai" in defaultIds)
            assertFalse("claude-opus-4-6" in defaultIds)
            assertFalse("claude-oai--6.1" in defaultIds)

            // In-flight routing still routes hidden claude-opus-4-6 seamlessly
            val lineup = checkNotNull(daemon.opened?.lineup())
            val askBody = buildJsonObject { put("model", "claude--claude-opus-4-6") }
            val route = DoorRoutingFixture().of(
                lineup,
                DoorAsk(askBody, "claude--claude-opus-4-6", "sess-1"),
                default = null,
                named = true,
            )
            assertEquals("claude", route?.provider?.key)
            assertEquals("claude-opus-4-6", route?.upstream)

            // Switch claude to All -> advertises claude-opus-4-6 live on /door/v1/models
            val allClaudeRes = patchModels("""{"provider":"claude","mode":"all"}""")
            assertEquals(HttpStatusCode.OK, allClaudeRes.status, allClaudeRes.bodyAsText())
            val allClaudeBody = jsonObj(allClaudeRes)
            assertEquals(5, allClaudeBody.getValue("total_served_models").jsonPrimitive.content.toInt())
            assertTrue("claude-opus-4-6" in doorModelIds())

            // Preset all exposes all 6 discovered models immediately
            val allPresetRes = patchModels("""{"preset":"all"}""")
            assertEquals(HttpStatusCode.OK, allPresetRes.status)
            assertEquals(6, doorModelIds().size)

            // Latest mode with disabled_ids hides gpt-6.2-codex while keeping gpt-6.2 (and never blocking new releases)
            val overrideRes = patchModels(
                """{"provider":"codex","mode":"latest","disabled_ids":["gpt-6.2-codex"]}""",
            )
            assertEquals(HttpStatusCode.OK, overrideRes.status, overrideRes.bodyAsText())
            val idsAfterOverride = doorModelIds()
            assertTrue("claude-oai--6.2" in idsAfterOverride)
            assertFalse("claude-oai--6.1" in idsAfterOverride)
            assertFalse("claude-oai--6.2-oai" in idsAfterOverride)

            // POST /api/gateway/refresh re-queries providers and returns refreshed snapshot
            val refreshRes = client.post("$baseUrl/api/gateway/refresh") {
                header("Authorization", "Bearer $mgmtKey")
            }
            assertEquals(HttpStatusCode.OK, refreshRes.status, refreshRes.bodyAsText())
            assertEquals("true", jsonObj(refreshRes).getValue("refreshed").jsonPrimitive.content)

            // Preset latest restores default latest-per-family selection (4 models)
            val resetRes = patchModels("""{"preset":"latest"}""")
            assertEquals(HttpStatusCode.OK, resetRes.status)
            assertEquals(4, doorModelIds().size)
        }

    @Test
    fun `custom preview uses terminal selectors while latest IDs stay independent of the saved choice`() =
        runBlocking {
            val request = """{"provider":"codex","mode":"latest","enabled_ids":["gpt-6.1[1m]","gone"],
                "disabled_ids":["gpt-6.2","gpt-6.2-codex"]}"""
            val snapshot = jsonObj(patchModels(request))
            val preview = snapshot.getValue("door_models_preview").jsonArray.map {
                it.jsonObject.getValue("id").jsonPrimitive.content
            }
            assertEquals(doorModelIds(), preview)
            assertEquals(listOf("claude-oai--6.1"), preview.filter { it.startsWith("claude-oai--") })
            val codex = snapshot.getValue("providers").jsonArray.map { it.jsonObject }
                .single { it.getValue("key").jsonPrimitive.content == "codex" }
            assertEquals(
                listOf("gpt-6.2", "gpt-6.2-codex"),
                codex.getValue("latest_ids").jsonArray.map { it.jsonPrimitive.content },
            )
            val selected = codex.getValue("models").jsonArray.map { it.jsonObject }
                .single { it.getValue("served").jsonPrimitive.content == "true" }
            assertEquals("gpt-6.1", selected.getValue("id").jsonPrimitive.content)
            assertEquals("false", selected.getValue("is_latest").jsonPrimitive.content)
        }

    @Test
    fun `a custom choice that names no model serves none of the provider's`() = runBlocking {
        val saved = patchModels("""{"provider":"codex","mode":"custom","enabled_ids":[" "],"disabled_ids":[]}""")

        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertEquals(emptyList<String>(), doorModelIds().filter { it.startsWith("claude-oai--") })
    }

    @Test
    fun `antigravity catalog resolves wire descriptions and factual fallback descriptions without hardcoded models`() {
        val entries = listOf(
            agyEntry("gemini-4-carbon", "Gemini 4 Carbon", "Wire description from agy", listOf("low", "high")),
            agyEntry("gemini-5-quartz", "Gemini 5 Quartz", "", listOf("low", "high")),
        )
        val catalog = ModelCatalog("claude-antigravity--", entries, defaultContextWindow = 1_048_576)
        val source = CatalogSource(ANTIGRAVITY_KEY, catalog)
        val built = CatalogBuild(DesktopFixtures.catalog).of(listOf(source)).models.associateBy { it.id }
        assertEquals("Wire description from agy", built.getValue("gemini-4-carbon").description)
        assertEquals(
            "Antigravity model with 1M context window and adjustable reasoning effort.",
            built.getValue("gemini-5-quartz").description,
        )
    }

    private fun agyEntry(id: String, label: String, desc: String, efforts: List<String>): ModelEntry = ModelEntry(
        id = id,
        label = label,
        description = desc,
        contextWindow = 1_048_576,
        discovered = true,
        listed = DiscoveredModel(
            id,
            label,
            1_048_576,
            runtimeMetadata = ModelRuntimeMetadata(
                listing = ModelListing(description = desc, efforts = efforts, reasons = efforts.isNotEmpty()),
            ),
        ),
    )

    @Test
    fun `patch defaults updates starting models and live knobs while validating inputs`() = runBlocking {
        val bad = patchDefaults("""{"show_reasoning":"invalid-mode"}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)

        val unknown = patchDefaults("""{"made_up_key":true}""")
        assertEquals(HttpStatusCode.BadRequest, unknown.status)

        val payload = """{"terminal_starting_model":"claude-codex--gpt-6.2","show_reasoning":"thinking",""" +
            """"reasoning_summary":"concise","replay_reasoning":false,"effort":"high"}"""
        val ok = patchDefaults(payload)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        val body = jsonObj(ok)
        val terminal = body.getValue("terminal").jsonObject
        assertEquals("claude-oai--6.2", terminal.getValue("starting_model_selector").jsonPrimitive.content)
        val defaults = body.getValue("defaults").jsonObject
        assertEquals("thinking", defaults.getValue("show_reasoning").jsonPrimitive.content)
        assertEquals("concise", defaults.getValue("reasoning_summary").jsonPrimitive.content)
        assertEquals("false", defaults.getValue("replay_reasoning").jsonPrimitive.content)
        assertEquals("high", defaults.getValue("effort").jsonPrimitive.content)
        val restartRequired = body.getValue("restart_required").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("effort" in restartRequired)
    }

    @Test
    fun `a custom filter without its list is refused naming the list, not taken as serving nothing`() = runBlocking {
        for (body in listOf(
            """{"provider":"codex","mode":"custom","enabled_ids":null}""",
            """{"provider":"codex","mode":"custom"}""",
            """{"providers":{"codex":{"mode":"custom","enabled_ids":null}}}""",
        )) {
            val refused = patchModels(body)
            assertEquals(HttpStatusCode.BadRequest, refused.status, body)
            assertTrue("enabled_ids" in jsonObj(refused).getValue("error").jsonPrimitive.content, body)
        }
    }

    @Test
    fun `a refused starting model says which defaults of the same request were saved`() = runBlocking {
        val refused = patchDefaults("""{"effort":"low","terminal_starting_model":"no-such-model"}""")

        assertFalse(refused.status == HttpStatusCode.OK, refused.bodyAsText())
        val saved = jsonObj(refused).getValue("saved").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("effort"), saved)
        val now = jsonObj(getGateway()).getValue("defaults").jsonObject.getValue("effort").jsonPrimitive.content
        assertEquals("low", now, "what the answer says was saved is what is served")
    }

    @Test
    fun `resolveSeatd detects standalone symlinked seatd on PATH or binDir instead of reporting missing`(
        @TempDir isolated: Path,
    ) {
        val home = Files.createDirectories(isolated.resolve("home"))
        val libDir = Files.createDirectories(home.resolve(".local/lib/seatd"))
        val binDir = Files.createDirectories(home.resolve(".local/bin"))
        val env = EnvReader {
            when (it) {
                "HOME" -> home.toString()
                "PATH" -> binDir.toString()
                else -> null
            }
        }
        val snapshot = GatewaySnapshot()

        val absent = snapshot.resolveSeatd(env)
        assertFalse(absent.installed)
        assertEquals("missing", absent.source)

        val realBin = libDir.resolve("seatd")
        Files.writeString(realBin, "#!/bin/sh\nexit 0\n")
        realBin.toFile().setExecutable(true)
        val link = binDir.resolve("seatd")
        Files.createSymbolicLink(link, realBin)
        Files.createSymbolicLink(libDir.resolve("seatd-pipe"), Path.of("seatd"))

        val standalone = snapshot.resolveSeatd(env)
        assertTrue(standalone.installed)
        assertEquals("system", standalone.source)
        assertEquals(link.toString(), standalone.path)
    }

    @Test
    fun `managedPolicySummary distinguishes other configured wrapper from missing policy`(
        @TempDir isolated: Path,
    ) {
        val snapshot = GatewaySnapshot()
        val file = isolated.resolve("managed-settings.json")
        val launch = isolated.resolve("desktop-launch")

        val otherJson = buildJsonObject {
            put("processWrapper", "/home/example/.local/bin/claude-door-launcher")
            put("parentSettingsBehavior", "merge")
        }
        val otherReading = ManagedReading(
            file = file,
            state = ManagedFile.Read(otherJson),
            read = listOf(file to otherJson),
            unread = emptyList(),
        )
        val (otherStatus, otherDetail) = snapshot.managedPolicySummary(WrapperSettings(otherReading, launch))
        assertEquals("other_wrapper", otherStatus)
        assertTrue("Code-tab wrapper" in otherDetail, otherDetail)
        assertTrue("/home/example/.local/bin/claude-door-launcher" in otherDetail, otherDetail)
        assertTrue("splice desktop wrapper --install" in otherDetail, otherDetail)

        val missingReading = ManagedReading(
            file = file,
            state = ManagedFile.Absent,
            read = emptyList(),
            unread = emptyList(),
        )
        val (missingStatus, missingDetail) = snapshot.managedPolicySummary(WrapperSettings(missingReading, launch))
        assertEquals("missing", missingStatus)
        assertTrue("Code-tab wrapper" in missingDetail, missingDetail)
        assertTrue("splice desktop wrapper --install" in missingDetail, missingDetail)

        val currentJson = buildJsonObject {
            put("processWrapper", launch.toString())
            put("parentSettingsBehavior", "merge")
        }
        val currentReading = ManagedReading(
            file = file,
            state = ManagedFile.Read(currentJson),
            read = listOf(file to currentJson),
            unread = emptyList(),
        )
        val (currentStatus, currentDetail) = snapshot.managedPolicySummary(WrapperSettings(currentReading, launch))
        assertEquals("current", currentStatus)
        assertTrue("Code-tab wrapper" in currentDetail, currentDetail)
    }

    private suspend fun getGateway(): HttpResponse =
        client.get("$baseUrl/api/gateway") { header("Authorization", "Bearer $mgmtKey") }

    private suspend fun patchModels(body: String): HttpResponse = client.patch("$baseUrl/api/gateway/models") {
        header("Authorization", "Bearer $mgmtKey")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun patchDefaults(body: String): HttpResponse = client.patch("$baseUrl/api/gateway/defaults") {
        header("Authorization", "Bearer $mgmtKey")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun doorModelIds(): List<String> {
        val res = client.get("$baseUrl/door/v1/models") { header("Authorization", "Bearer $terminalKey") }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        val body = json.parseToJsonElement(res.bodyAsText()).jsonObject
        return body.getValue("data").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    private suspend fun jsonObj(res: HttpResponse): JsonObject =
        json.parseToJsonElement(res.bodyAsText()).jsonObject
}

internal class StubServedProvider(
    override val key: String,
    override val authKind: String?,
    override val usesLogin: Boolean,
    override val forwardsClientAuth: Boolean,
    models: List<ModelEntry>,
) : ServedProvider {
    override val catalog: ModelCatalog = ModelCatalog(
        discoveryPrefix = if (key == "claude") "claude--" else "claude-$key--",
        models = models,
        defaultContextWindow = 200_000,
    )
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = models.firstOrNull()?.id
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val maxRequestBytes: Int = 1_048_576
    override val requestReadTimeoutMs: Long = 30_000L

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("unused in route test")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("unused in route test")
}
