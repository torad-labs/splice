// NEW: gateway-no-heads. One provider as the gateway reads it (ServedProvider): its catalog, tiers, login and plan
// windows from the provider's own config and credential, and the two calls that run a turn, which go to its runtime.
package splice.app.head

import io.ktor.server.application.ApplicationCall
import splice.app.control.GatewayBilling
import splice.app.control.GatewayBooks
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.app.head.books.AssembledRoute
import splice.app.provider.ProviderBuild
import splice.app.provider.ProviderLogins
import splice.app.provider.ServedProvider
import splice.app.provider.ServedTarget
import splice.auth.WiredAccounts
import splice.core.auth.ClientAuthProvider
import splice.core.model.ModelCatalog
import splice.core.topology.ChatEffortVocabularyConfig
import splice.core.topology.DialectWires
import splice.core.topology.ProviderFamilyRule
import splice.core.usage.QuotaFull
import splice.desktop.ProviderLogin
import splice.head.GatewayTurn
import splice.head.ProviderHealth
import splice.usage.quota.HeadUsageSource
import splice.usage.sources.UsageStoreSource

internal class ServedProviderRoute(
    override val key: String,
    private val ctx: ProviderBuild,
    private val route: AssembledRoute,
    private val logins: ProviderLogins,
    override val target: ServedTarget,
) : ServedProvider {
    override val catalog: ModelCatalog get() = ctx.catalog

    override val booksKey: String get() = ctx.key

    override val authKind: String? get() = ctx.providerCfg.auth.kind

    override val localRuntimeUrl: String? get() = ctx.providerCfg.takeIf { it.isLocal }?.baseUrl

    override val tiers: Map<String, String> get() = catalog.live().client.tierModels

    override val pinnedModel: String?
        get() {
            val current = catalog.live()
            return if (current.client.firstModel?.pin == true || current.client.publishedOnly) {
                current.pinnedModel.takeIf(String::isNotBlank)
            } else {
                ctx.providerCfg.pinnedModel ?: current.models.firstOrNull()?.id
            }
        }

    override val configuredPinnedModel: String? get() = ctx.providerCfg.pinnedModel

    override val dialect: String? get() = DialectWires.name(ctx.providerCfg.dialect)

    override val effortVocabulary: ChatEffortVocabularyConfig? get() = ctx.providerCfg.quirks.chatEffortVocabulary

    override val reasoningEffort: Boolean? get() = ctx.providerCfg.quirks.reasoningEffort

    override val usage: HeadUsageSource =
        UsageStoreSource(route.books.stores.usageStore, route.books.stores.quota, route.books.quota.pollers)

    override val books: GatewayBooks = GatewayBooks(
        provider = key,
        key = ctx.key,
        sources = route.sources,
        usageWarning = UsageWarningSource {
            ctx.cfg.current().let { UsageWarning(warnPct = it.usageWarnPct, warnTokens5h = it.usageWarnTokens5h) }
        },
        billing = GatewayBilling(ctx.providerCfg.auth.kind, ProviderFamilyRule().of(key, ctx.providerCfg), ctx.catalog),
        runtime = route.runtime,
        accounts = route.accounts,
    )

    override val forwardsClientAuth: Boolean get() = route.wired.auth is ClientAuthProvider

    override val usesLogin: Boolean
        get() = logins.usesLogin(forwardsClientAuth, ctx.providerCfg.auth.kind)

    override val maxRequestBytes: Int get() = ctx.cfg.current().maxRequestBytes

    override val requestReadTimeoutMs: Long get() = ctx.cfg.current().requestReadTimeoutMs

    override val clientWallMs: Long get() = ctx.faultPlan.clientWallMs

    override suspend fun accounts(nowSeconds: Long) = GatewayAccounts.of(key, route, nowSeconds)

    override fun quotaFull(): QuotaFull? = route.runtime.quotaFull()

    override fun health(): ProviderHealth = route.runtime.health()

    override suspend fun login(): ProviderLogin = logins.of(
        liveLoginAuth(),
        forwardsClientAuth,
        route.wired.liveAccounts.filter { it.credential.present }.map { it.label },
        ctx.faultPlan.loginCommand,
    )

    /** The login a turn would use now, as the pool's live list names it. */
    private fun liveLoginAuth() = route.wired.liveAccounts
        .takeIf { it.isNotEmpty() }
        ?.let(WiredAccounts::providerAccount)
        ?.auth
        ?: route.wired.auth

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = route.runtime.serve(call, turn)

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = route.runtime.countTokens(call, turn)
}
