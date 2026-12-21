// Regression tests proving cold-start DesktopLineup includes CommandCredential-backed providers before turn 1
// and drops them honestly only after a credential command run actually fails.
package splice.app.desktop.catalog

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ProviderLogins
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.auth.CommandCredential
import splice.core.auth.CredentialRun
import splice.core.auth.CredentialRunResult
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.usage.QuotaFull
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.head.GatewayTurn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path
import java.time.Instant

class DesktopLineupCommandCredentialTest {
    @Test
    fun `cold-start DesktopLineup includes CommandCredential provider before turn 1`(@TempDir tmp: Path) = runTest {
        val credential = CommandCredential(
            run = CredentialRun { error("listing models must not execute a helper") },
            clock = WallClock { 100_000L },
        )
        val providers = buildProviders(tmp, commandProvider(credential))

        val lineup = providers.lineup()
        assertTrue(lineup.leftOut.isEmpty(), "cold-start command provider must not be left out: ${lineup.leftOut}")
        assertEquals(listOf("acme"), lineup.providers.map { it.key })
        assertNotNull(lineup.find("claude-acme--acme-pro"))
    }

    @Test
    fun `DesktopLineup drops CommandCredential provider after command fails and restores it on renewal`(
        @TempDir tmp: Path,
    ) = runTest {
        var result: CredentialRunResult = CredentialRunResult.Failed("not logged in", said = true)
        val credential = CommandCredential(
            run = CredentialRun { result },
            clock = WallClock { 100_000L },
        )
        val providers = buildProviders(tmp, commandProvider(credential))

        // Cold start is included before turn 1.
        assertNotNull(providers.lineup().find("claude-acme--acme-pro"))

        // Turn 1 runs the command and fails -> provider is honestly dropped as LeftOut.
        assertNull(credential.credentials())
        val afterFail = providers.lineup()
        assertTrue(afterFail.providers.isEmpty())
        assertEquals(listOf("acme"), afterFail.leftOut.map { it.provider })
        assertNull(afterFail.find("claude-acme--acme-pro"))

        // After signing in / renewing successfully -> provider returns to the lineup.
        result = CredentialRunResult.Key("tok-signed-in", Instant.ofEpochMilli(900_000L))
        credential.renewNow()
        val afterRenew = providers.lineup()
        assertTrue(afterRenew.leftOut.isEmpty(), afterRenew.leftOut.toString())
        assertNotNull(afterRenew.find("claude-acme--acme-pro"))
    }

    private fun buildProviders(tmp: Path, provider: ServedProvider): DesktopProviders {
        val published = PublishedCatalog(
            CatalogFile(tmp.resolve("model-catalog.json"), LogSink {}),
            Dispatchers.IO,
        )
        return DesktopProviders(
            serving = ServingProviders { listOf(provider) },
            desktopOnly = ServingProviders { emptyList() },
            aliases = SelectorAliases(listOf(provider.key)),
            published = published,
        )
    }

    private fun commandProvider(credential: CommandCredential): ServedProvider {
        val logins = ProviderLogins()
        return object : ServedProvider {
            override val key: String = "acme"
            override val authKind: String = "command"
            override val catalog: ModelCatalog = ModelCatalog(
                discoveryPrefix = "claude-acme--",
                pinnedModel = "acme-pro",
                models = listOf(ModelEntry(id = "acme-pro", label = "Acme Pro", contextWindow = 200_000L)),
                defaultContextWindow = 200_000L,
            )
            override val tiers: Map<String, String> = emptyMap()
            override val pinnedModel: String = "acme-pro"
            override val dialect: String = "openai-chat"
            override val usage: HeadUsageSource = HeadUsageSource { UsageView(0L, 0, null) }
            override val usesLogin: Boolean = false
            override val forwardsClientAuth: Boolean = false
            override val maxRequestBytes: Int = 1_000_000
            override val requestReadTimeoutMs: Long = 10_000L
            override fun quotaFull(): QuotaFull? = null
            override suspend fun login(): ProviderLogin = logins.of(
                auth = credential,
                forwardsCaller = false,
                labels = emptyList(),
                signIn = "splice login acme",
            )
            override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = Unit
            override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = Unit
        }
    }
}
