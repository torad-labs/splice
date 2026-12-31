// NEW: LAYOUT-01 — control-owned adapters into the usage feature's projection, so the usage routes read their facts
// without importing ManagedHead or any other control-plane record.
// usage-gateway-turns (Nov 30, 2026): the usage, perf and economics readers read providers, never heads. Every turn runs
// through the gateway on its provider's runtime and is booked under the provider's books key (GatewayBooks), and heads
// are not supported any more, so a row per head read zero on a machine that ran gateway sessions all day, and a provider
// with no head had no row at all. One row per provider the gateway serves, keyed by its books key. The status line is
// still named by head (StatuslineHeads).
package splice.app.control

import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.storage.config.StatePaths
import splice.storage.retired.RetiredHeads
import splice.usage.UsageBilling
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.UsageHeads
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.PerfSourceFiles

internal object UsageHeadAdapter {
    /** Every provider the gateway serves, one row per books key, read at call time: the door opens after the control
     *  plane is built, and a provider's label and thresholds are read as they are now. */
    fun providers(
        books: GatewayBooksSource,
        native: ClaudeLoginPlacesSource = ClaudeLoginPlacesSource { null },
    ): UsageHeads = object : UsageHeads {
        override fun all(): List<UsageHead> = books().map { adapt(it, native) }

        override fun providerResetForMs(key: String): Long =
            books().firstOrNull { it.key == key }?.runtime?.providerResetForMs() ?: 0L
    }

    /** The console's providers: the gateway's books once the door has opened, none before it. */
    fun consoleBooks(ports: ObservationPorts): GatewayBooksSource =
        GatewayBooksSource { ports.gatewayBooks?.invoke().orEmpty() }

    /** The by-name lookup the usage readers share: a provider by the key its books are kept under; and, for the turns
     *  read, a head of [heads] on the caller's own Claude login and the commands a person removed, whose rows stay under
     *  [paths]. */
    fun lookup(
        books: GatewayBooksSource,
        retired: RetiredHeads,
        paths: StatePaths,
        native: ClaudeLoginPlacesSource = ClaudeLoginPlacesSource { null },
        heads: Map<String, ManagedHead> = emptyMap(),
    ): UsageHeadLookup = object : UsageHeadLookup {
        override fun byName(name: String): List<UsageHead> = books().filter { it.key == name }.map { adapt(it, native) }

        override fun unlisted(name: String): List<UsageHead> =
            listOfNotNull(heads[name]?.takeIf { it.authSurface.authKind == CLIENT_AUTH_KIND }?.let(::onOwnPort))
                .ifEmpty { removed(name) }

        private fun removed(name: String): List<UsageHead> = retired.all()
            .filter { it.key == name || it.command == name }
            .map { removed ->
                UsageHead(
                    key = removed.key,
                    label = removed.command,
                    usage = HeadUsageSource { UsageView(outputTokens5h = 0, entries = 0, ratelimit = null) },
                    warn = UsageHeadWarn(warnPct = 0, warnTokens5h = 0),
                    sinks = UsageHeadSinks(
                        perfRows = PerfSourceFiles(paths).rowsFor(removed.key),
                    ),
                )
            }

        override fun billing(key: String): UsageBilling? {
            val billing = books().firstOrNull { it.key == key }?.billing ?: return null
            val auth = billing.authKind?.let(AuthKindRegistry::from)
            return when {
                billing.family == "local" -> UsageBilling.LOCAL_RUNTIME
                auth?.isOAuth == true || auth == AuthKind.Client -> UsageBilling.SUBSCRIPTION
                else -> UsageBilling.API_RATE
            }
        }
    }

    /** The turns [head] took on its own port, which only its own books hold. */
    private fun onOwnPort(head: ManagedHead): UsageHead = UsageHead(
        key = head.head.key,
        label = head.head.label,
        usage = head.sources.usage,
        warn = head.usageWarning.read().let { UsageHeadWarn(it.warnPct, it.warnTokens5h) },
        sinks = UsageHeadSinks(perfRows = head.sources.perfRows),
    )

    /** One provider's books as a usage row: keyed by the key they are kept under, labelled and marked with the provider.
     *  A provider that forwards its callers' Claude logins reads its windows from Accounts' native places, as a head on
     *  it did, never from the provider-wide tracker. */
    private fun adapt(books: GatewayBooks, native: ClaudeLoginPlacesSource): UsageHead {
        val client = books.billing.authKind == CLIENT_AUTH_KIND
        return UsageHead(
            key = books.key,
            label = books.provider,
            usage = if (client) {
                NativeUsageSource(books.key, books.sources.usage, books.accounts, native)
            } else {
                books.sources.usage
            },
            warn = books.usageWarning.read().let { UsageHeadWarn(it.warnPct, it.warnTokens5h) },
            sinks = UsageHeadSinks(
                perf = books.sources.perf,
                perfRows = books.sources.perfRows?.let { if (client) NativeAccountRows(it) else it },
                economics = books.sources.economics,
                accountPool = books.accounts,
            ),
            statusline = UsageHeadStatusline(catalog = books.billing.catalog),
            anthropicUpstream = client,
        )
    }
}
