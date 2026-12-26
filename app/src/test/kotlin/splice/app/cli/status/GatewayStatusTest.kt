// Nov 30, 2026 (0.7.0): `splice status` prints what the gateway serves. Each case here goes the whole way a person's
// screen does: the daemon's own GET /api/gateway answer (GatewaySnapshot, over a DaemonDesktop opened on the providers
// given), read by the CLI's GatewayLineupJson, drawn by the status table. Before, status walked splice.toml's heads: it
// printed a row per head and missed a provider the gateway served with no head.
package splice.app.cli.status

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.gateway.GatewaySnapshot
import splice.app.desktop.DaemonDesktop
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.head.GateHealth
import splice.core.head.RateLimitHealth
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayLineupJson
import splice.desktop.ProviderLogin
import splice.desktop.setup.DesktopAppLibrary
import splice.head.GatewayTurn
import splice.head.ProviderHealth
import splice.setup.testing.StatusRows
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path

class GatewayStatusTest {
    private val signedOut = "it is signed out; sign in with `splice login kimi`"

    private fun provider(kind: String) =
        ProviderConfig(dialect = Dialect.OPENAI_RESPONSES, baseUrl = "https://example.invalid", auth = AuthConfig(kind))

    private val providers = mapOf(
        "codex" to provider("chatgpt-oauth"),
        "deepseek" to provider("api-key"),
        "kimi" to provider("kimi-oauth"),
    )

    private val served = listOf(
        StubProvider(
            "codex",
            listOf("gpt-6.2", "gpt-6.2-codex"),
            health = ProviderHealth(0, 2, RateLimitHealth(1, 0), GateHealth(), mapOf("tone" to 1L, "seed" to 12L)),
        ),
        StubProvider("deepseek", listOf("deepseek-v4")),
        StubProvider("kimi", listOf("kimi-k3"), ProviderLogin.Missing(signedOut)),
    )

    /** The lines `splice status` draws from the gateway of a daemon on [topology], serving [served] and unable to
     *  build [unbuilt]. */
    private fun status(tmp: Path, topology: Topology, unbuilt: Map<String, String> = emptyMap()): List<String> {
        val lineup = checkNotNull(GatewayLineupJson().parse(gatewayAnswer(tmp, topology, unbuilt)))
        return StatusRows().lines(lineup)
    }

    private fun gatewayAnswer(tmp: Path, topology: Topology, unbuilt: Map<String, String> = emptyMap()): String {
        val home = Files.createDirectories(tmp.resolve("home"))
        val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("config").toString())
        val env = EnvReader { vars[it] }
        val paths = StatePaths(baseOverride = tmp.resolve("state"), envReader = env, homeDir = home)
        val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList())
        val daemon = DaemonDesktop(topology, paths, log = {}, library = library)
        return runBlocking {
            daemon.open(
                providers = object : ServingProviders {
                    override fun invoke(): List<ServedProvider> = served

                    override fun unbuilt(): Map<String, String> = unbuilt
                },
                desktopOnly = ServingProviders { emptyList() },
                controlPort = 3096,
                rosters = ModelRosters(paths, LogSink {}, EndpointModels(env)),
                poolRosters = PoolCatalogRosters(emptyMap()) { null },
            )
            val opened = checkNotNull(daemon.opened)
            GatewaySnapshot().build(daemon, opened, ConfigService(paths, envReader = env, log = {})).toString()
        }
    }

    @Test
    fun `a gateway-only install with no heads lists every provider it serves, each ready`(
        @TempDir tmp: Path,
    ) {
        val lines = status(tmp, Topology(providers = providers))

        val codex = lines.single { it.contains("codex") }
        val deepseek = lines.single { it.contains("deepseek") }
        assertTrue(Regex("codex\\s+2\\s").containsMatchIn(codex) && codex.trimEnd().endsWith("ready"), codex)
        assertTrue(Regex("deepseek\\s+1\\s").containsMatchIn(deepseek), deepseek)
        assertTrue(deepseek.trimEnd().endsWith("ready"), deepseek)
        assertFalse(lines.any { "not set up yet" in it }, lines.joinToString("\n"))
        assertEquals(4, lines.size, "the header and one row per provider:\n${lines.joinToString("\n")}")
    }

    @Test
    fun `a provider the gateway left out says the gateway's own reason`(@TempDir tmp: Path) {
        val kimi = status(tmp, Topology(providers = providers)).single { it.contains("kimi") }

        assertTrue(kimi.contains("left out: $signedOut"), kimi)
        assertTrue(kimi.trimStart().startsWith("!"), "a provider that serves nothing is not drawn live: $kimi")
    }

    @Test
    fun `a provider the gateway could not start is a row with the daemon's reason`(@TempDir tmp: Path) {
        val reason = "provider muse (auth muse-oauth) cannot use dialect anthropic-passthrough"
        val lines = status(tmp, Topology(providers = providers), unbuilt = mapOf("muse" to reason))

        val muse = lines.single { it.contains("muse") }
        assertTrue(muse.contains("not running: $reason"), muse)
        assertTrue(muse.trimStart().startsWith("!"), "a provider that serves nothing is not drawn live: $muse")
        assertEquals(5, lines.size, lines.joinToString("\n"))
    }

    @Test
    fun `the lineup the CLI reads names every provider of the daemon's answer`(@TempDir tmp: Path) {
        val answer = gatewayAnswer(tmp, Topology(providers = providers))
        val lineup: GatewayLineup = checkNotNull(GatewayLineupJson().parse(answer))

        assertEquals(listOf("codex", "deepseek"), lineup.served.map { it.key })
        assertEquals(listOf(signedOut), lineup.providers.mapNotNull { it.leftOut })
    }

    /** Doctor and the console name what a provider's turns ran without from this list. */
    @Test
    fun `the lineup carries the request fields each provider's turns ran without`(@TempDir tmp: Path) {
        val answer = gatewayAnswer(tmp, Topology(providers = providers))
        val lineup = checkNotNull(GatewayLineupJson().parse(answer))

        assertTrue(
            """"left_out_fields":[{"field":"seed","turns":12},{"field":"tone","turns":1}]""" in answer,
            "most turns first: $answer",
        )
        assertEquals(mapOf("seed" to 12L, "tone" to 1L), lineup.owning("codex")?.leftOutFields)
        assertEquals(emptyMap<String, Long>(), lineup.owning("deepseek")?.leftOutFields)
    }

    /** Doctor reports a provider's errors from these counters, which only a head's /api/heads entry carried. */
    @Test
    fun `the lineup carries each served provider's error counters`(@TempDir tmp: Path) {
        val lineup = checkNotNull(GatewayLineupJson().parse(gatewayAnswer(tmp, Topology(providers = providers))))

        val codex = checkNotNull(lineup.health["codex"])
        assertEquals(2L, codex.providerErrors)
        assertEquals(1L, codex.rateLimit?.providerTurns)
        assertNull(lineup.health["kimi"], "a provider left out runs no turns")
    }
}

/** A provider the gateway serves, with [models] and the [login] the gateway reads. */
private class StubProvider(
    override val key: String,
    models: List<String>,
    private val login: ProviderLogin = ProviderLogin.Ready,
    private val health: ProviderHealth? = null,
) : ServedProvider {
    override val catalog: ModelCatalog = ModelCatalog(
        discoveryPrefix = "claude-$key--",
        models = models.map { ModelEntry(it, it, contextWindow = 200_000) },
        defaultContextWindow = 200_000,
    )
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = models.firstOrNull()
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val usesLogin: Boolean = true
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int = 1_048_576
    override val requestReadTimeoutMs: Long = 30_000L

    override fun quotaFull(): QuotaFull? = null

    override fun health(): ProviderHealth? = health

    override suspend fun login(): ProviderLogin = login

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("no turn runs in a status test")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("no turn runs in a status test")
}
