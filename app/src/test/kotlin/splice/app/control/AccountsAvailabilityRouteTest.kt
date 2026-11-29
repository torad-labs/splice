package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.config.ConfigService
import splice.core.config.MgmtKey
import splice.core.config.StatePaths
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaView
import splice.core.usage.QuotaWindowView
import splice.core.util.JsonScalars
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountsAvailabilityRouteTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private lateinit var control: ControlServer
    private lateinit var mgmtKey: String
    private val port: Int get() = control.listeningPort

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths, log = {})
        mgmtKey = mgmt.get()
        val observed = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())
        val heads = mapOf(
            "claudex" to codexHead(observed),
            "claude-grok" to grokHead(observed),
            "claude-kimi" to fakeManagedHead("claude-kimi", running = false, authKind = "kimi-oauth"),
        )
        control = controlServerFor(
            port = 0,
            heads = heads,
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        control.ports.declaredHeads = DeclaredHeads {
            mapOf(
                "claudex" to DeclaredHead(provider = "codex", models = null),
                "claude-grok" to DeclaredHead(provider = "grok", models = null),
                "claude-kimi" to DeclaredHead(provider = "kimi", models = null),
            )
        }
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    @Test
    fun `GET availability requires management key and returns live provider statuses and ready models`() =
        runBlocking {
            val unauth = client.get("http://127.0.0.1:$port/api/accounts/availability")
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)

            val ok = client.get("http://127.0.0.1:$port/api/accounts/availability") {
                header("Authorization", "Bearer $mgmtKey")
            }
            assertEquals(HttpStatusCode.OK, ok.status)
            val body = Json.parseToJsonElement(ok.bodyAsText()).jsonObject
            assertEquals(1, JsonScalars.int(body, "version"))
            val providers = body.getValue("providers").jsonArray.map { it.jsonObject }
                .associateBy { JsonScalars.str(it, "provider") }
            assertEquals("available", JsonScalars.str(providers["codex"], "status"))
            assertEquals(1, JsonScalars.int(providers["codex"], "open_accounts"))
            assertEquals("exhausted", JsonScalars.str(providers["grok"], "status"))
            assertEquals(0, JsonScalars.int(providers["grok"], "open_accounts"))
            assertEquals("offline", JsonScalars.str(providers["kimi"], "status"))

            val availableModels = body.getValue("available_models").jsonArray.mapNotNull(JsonScalars::str)
            assertTrue("claude-codex--gpt-6.2-sol" in availableModels, "$availableModels")
            val unavailable = body.getValue("unavailable_providers").jsonArray.mapNotNull {
                JsonScalars.str(it.jsonObject, "provider")
            }
            assertTrue("grok" in unavailable && "kimi" in unavailable, "$unavailable")
        }

    private fun codexHead(observed: Long): ManagedHead {
        val pool = HeadAccountPoolSource {
            HeadAccountPoolView(
                selectedLabel = "primary",
                accounts = listOf(
                    HeadAccountView(
                        label = "primary",
                        primary = true,
                        selected = true,
                        available = true,
                        plan = "pro",
                        quota = HeadAccountQuota(
                            sevenDay = HeadAccountWindow(41.0, FUTURE_RESET, WEEK_SECONDS),
                            observedAtEpochSeconds = observed,
                        ),
                    ),
                ),
                lastSwitch = null,
            )
        }
        val catalog = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(ModelEntry(id = "gpt-6.2-sol", label = "GPT 6.2", contextWindow = 200_000)),
            defaultContextWindow = 200_000L,
            pinnedModel = "gpt-6.2-sol",
        )
        return fakeManagedHead(
            key = "claudex",
            running = true,
            authKind = "chatgpt-oauth",
            parts = FakeHeadParts(pool = pool, catalog = catalog),
        )
    }

    private fun grokHead(observed: Long): ManagedHead {
        val quota = QuotaView(
            fiveHour = null,
            sevenDay = QuotaWindowView(100, FUTURE_RESET, observed, WEEK_SECONDS),
            plan = "supergrok",
        )
        val catalog = ModelCatalog(
            discoveryPrefix = "claude-grok--",
            models = listOf(ModelEntry(id = "grok-4", label = "Grok 4", contextWindow = 200_000)),
            defaultContextWindow = 200_000L,
            pinnedModel = "grok-4",
        )
        return fakeManagedHead(
            key = "claude-grok",
            running = true,
            authKind = "grok-oauth",
            parts = FakeHeadParts(quota = quota, catalog = catalog),
        )
    }

    private data class FakeHeadParts(
        val pool: HeadAccountPoolSource? = null,
        val quota: QuotaView? = null,
        val catalog: ModelCatalog? = null,
    )

    private fun fakeManagedHead(
        key: String,
        running: Boolean,
        authKind: String,
        parts: FakeHeadParts = FakeHeadParts(),
    ): ManagedHead {
        val head = object : Head {
            override val key: String = key
            override val label: String = key
            override val port: Int = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot(): HeadHealth = HeadHealth(running, running, port, "test")
        }
        val auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe(): AuthDescription = AuthDescription(true, authKind, emptyMap())
        }
        val sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, RateLimitView(null, null, null), parts.quota) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int): String = ""
                override fun path(): String = ""
            },
        )
        return ManagedHead(
            head = head,
            auth = auth,
            sources = sources,
            usageWarning = UsageWarningSource { UsageWarning(80, 1_000_000L) },
            authSurface = HeadAuthSurface(authKind = authKind, accountPool = parts.pool),
            statusline = StatuslineContext(catalog = parts.catalog),
        )
    }
}

private const val FUTURE_RESET = 4_102_444_800L
private const val WEEK_SECONDS = 604_800L
