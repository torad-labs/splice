// End-to-end HTTP tests through DesktopDoor.messages for auto-mode security review detection and routing:
// verifies AutoModeReviewMarker matches both bare string and block-array system prompts (with billing header),
// routes non-Anthropic auto-mode reviews cleanly, and preserves session provider affinity on mixed lineups.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.DoorHttpFixture.doorRig
import splice.app.desktop.DoorHttpFixture.recordingProvider
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.head.GatewayTurn
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

internal class DesktopDoorTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Codex-only door refuses normal bare Claude model but routes auto-mode reviews (string and block system)`() =
        UserHome.within(tempDir.resolve("home-codex-only")) {
            testApplication {
                val served = mutableListOf<Pair<String, String>>()
                val codex = recordingProvider(
                    key = "codex",
                    pinned = "gpt-6.2-sol",
                    models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
                    recorded = served,
                )
                val rig = doorRig(tempDir.resolve("state-1"), listOf(codex))
                routing { post("/door/v1/messages") { rig.door.messages(call) } }

                val turn = postMsg(client, rig.token, "sess-codex", msgBody("claude-codex--gpt-6.2-sol"))
                assertEquals(HttpStatusCode.OK, turn.status, turn.bodyAsText())

                val normalSonnet = postMsg(client, rig.token, "sess-codex", msgBody("claude-sonnet-5"))
                assertEquals(HttpStatusCode.BadRequest, normalSonnet.status)
                assertTrue("claude-sonnet-5" in normalSonnet.bodyAsText())

                val reviewStr = """{"model":"claude-sonnet-5","max_tokens":64,""" +
                    """"system":"$REVIEW_OPENING\nCheck action.",""" +
                    """"messages":[{"role":"user","content":"rm -rf tmp"}]}"""
                assertEquals(HttpStatusCode.OK, postMsg(client, rig.token, "sess-codex", reviewStr).status)

                val reviewBlocks = """{"model":"claude-sonnet-5","max_tokens":64,"system":[""" +
                    """{"type":"text","text":"x-anthropic-billing-header: cc_version=2.1.330;"},""" +
                    """{"type":"text","text":"$REVIEW_OPENING Evaluate."}""" +
                    """],"messages":[{"role":"user","content":"ls"}]}"""
                assertEquals(HttpStatusCode.OK, postMsg(client, rig.token, "sess-codex", reviewBlocks).status)

                assertEquals(
                    listOf("codex" to "gpt-6.2-sol", "codex" to "gpt-6.2-sol", "codex" to "gpt-6.2-sol"),
                    served,
                )
            }
        }

    @Test
    fun `mixed door keeps Codex session affinity across Anthropic auto-mode review`() =
        UserHome.within(tempDir.resolve("home-mixed")) {
            testApplication {
                val served = mutableListOf<Pair<String, String>>()
                val codex = recordingProvider(
                    key = "codex",
                    pinned = "gpt-6.2-sol",
                    models = listOf(ModelEntry("gpt-6.2-sol", "GPT-6.2 Sol", contextWindow = 272_000)),
                    tiers = mapOf("haiku" to "gpt-6-mini"),
                    recorded = served,
                )
                val claude = recordingProvider(
                    key = "claude",
                    pinned = "claude-sonnet-5",
                    models = listOf(
                        ModelEntry("claude-sonnet-5", "Sonnet 5", contextWindow = 200_000),
                        ModelEntry("claude-haiku-4-5", "Haiku 4.5", contextWindow = 200_000),
                    ),
                    recorded = served,
                )
                val rig = doorRig(tempDir.resolve("state-2"), listOf(codex, claude))
                routing { post("/door/v1/messages") { rig.door.messages(call) } }

                assertEquals(
                    HttpStatusCode.OK,
                    postMsg(client, rig.token, "sess-mix", msgBody("claude-codex--gpt-6.2-sol")).status,
                )
                val review = """{"model":"claude-sonnet-5","max_tokens":64,""" +
                    """"system":"$REVIEW_OPENING",""" +
                    """"messages":[{"role":"user","content":"ls"}]}"""
                assertEquals(HttpStatusCode.OK, postMsg(client, rig.token, "sess-mix", review).status)
                assertEquals(HttpStatusCode.OK, postMsg(client, rig.token, "sess-mix", msgBody("haiku")).status)

                assertEquals(
                    listOf("codex" to "gpt-6.2-sol", "claude" to "claude-sonnet-5", "codex" to "gpt-6-mini"),
                    served,
                )
            }
        }

    @Test
    fun `a refused terminal request never reaches the Desktop-only provider on a mixed door`() =
        UserHome.within(tempDir.resolve("home-terminal")) {
            testApplication {
                val served = mutableListOf<Pair<String, String>>()
                val regular = recordingProvider(
                    "claude",
                    "claude-sonnet-5",
                    listOf(ModelEntry("claude-sonnet-5", "Sonnet", contextWindow = 200_000)),
                    recorded = served,
                )
                val desktop = recordingProvider(
                    "antigravity",
                    "gemini-4-carbon",
                    listOf(ModelEntry("gemini-4-carbon", "Carbon", contextWindow = 200_000)),
                    recorded = served,
                )
                val rig = doorRig(tempDir.resolve("state-terminal"), listOf(regular), listOf(desktop))
                routing { post("/door/v1/messages") { rig.door.messages(call) } }

                val body = msgBody("claude-antigravity--gem-4-carbon")
                val refused = postMsg(client, rig.token, "sess-terminal", body)
                assertEquals(HttpStatusCode.BadRequest, refused.status)
                assertTrue("requires Claude Desktop" in refused.bodyAsText())
                assertTrue(served.isEmpty(), served.toString())
            }
        }

    private suspend fun postMsg(client: HttpClient, token: String, session: String, body: String): HttpResponse =
        client.post("/door/v1/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(SESSION_HEADER, session)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private fun msgBody(model: String): String =
        """{"model":"$model","max_tokens":64,"messages":[{"role":"user","content":"hi"}]}"""

}

internal object DoorHttpFixture {
    suspend fun doorRig(
        stateDir: Path,
        serving: List<ServedProvider>,
        desktopOnly: List<ServedProvider> = emptyList(),
    ): Rig {
        val log = LogSink {}
        val paths = StatePaths(baseOverride = stateDir)
        val published = PublishedCatalog(CatalogFile(paths.modelCatalogFile, log), Dispatchers.IO)
        val providers = DesktopProviders(
            serving = ServingProviders { serving },
            desktopOnly = ServingProviders { desktopOnly },
            aliases = SelectorAliases(serving.map { it.key }),
            published = published,
        )
        providers.publish()
        val terminal = TerminalDoor(Topology(), paths, log)
        val (_, terminalCaller) = terminal.open(providers, "http://127.0.0.1:3096/door")
        val token = requireNotNull(requireNotNull(terminal.launch()).env["ANTHROPIC_AUTH_TOKEN"])
        val desktopKey = DesktopKey(paths.desktopKeyFile, log)
        val records = DesktopRecords(paths.desktopFile, log)
        records.update { it.copy(on = true) }
        val desktop = DesktopCaller(desktopKey, records, log)
        val door = DesktopDoor(callers = listOf(terminalCaller, desktop), providers = providers)
        return Rig(door, token, desktopKey.get())
    }

    fun recordingProvider(
        key: String,
        pinned: String,
        models: List<ModelEntry>,
        tiers: Map<String, String> = emptyMap(),
        recorded: MutableList<Pair<String, String>>,
    ): ServedProvider = object : ServedProvider {
        override val key: String = key
        override val catalog: ModelCatalog = ModelCatalog(
            discoveryPrefix = "claude-$key--",
            pinnedModel = pinned,
            models = models,
            defaultContextWindow = 200_000,
        )
        override val tiers: Map<String, String> = tiers
        override val pinnedModel: String = pinned
        override val dialect: String? = null
        override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
        override val usesLogin: Boolean = true
        override val forwardsClientAuth: Boolean = false
        override val maxRequestBytes: Int = 1_000_000
        override val requestReadTimeoutMs: Long = 10_000L
        override fun quotaFull(): QuotaFull? = null
        override suspend fun login(): ProviderLogin = ProviderLogin.Ready
        override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
            val body = Json.parseToJsonElement(turn.body.decodeToString()).jsonObject
            val model = body.getValue("model").jsonPrimitive.content
            recorded += key to model
            call.respondText(
                """{"id":"msg_1","type":"message","role":"assistant","content":[],"model":"$model"}""",
                ContentType.Application.Json,
            )
        }
        override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
            val body = Json.parseToJsonElement(turn.body.decodeToString()).jsonObject
            recorded += key to body.getValue("model").jsonPrimitive.content
            call.respondText("""{"input_tokens":17}""", ContentType.Application.Json)
        }
    }

    data class Rig(val door: DesktopDoor, val token: String, val desktop: String)
}

// The first sentence of Claude Code's auto-mode review prompt as Claude Code sends it, written out here rather than
// read from AutoModeReviewMarker: a marker that no longer matches what the client sends has to fail these tests.
internal const val REVIEW_OPENING = "You are a security monitor for autonomous AI coding agents."
