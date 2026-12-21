// NEW: LAYOUT-01 — control-owned adapters into the usage feature's projection, so the usage routes read their facts
// without importing ManagedHead or any other control-plane record.
// usage-gateway-turns (Nov 30, 2026): the usage, perf and economics readers read providers, never heads. Every turn runs
// through the gateway on its provider's runtime and is booked under the provider's books key (GatewayBooks), and heads
// are not supported any more, so a row per head read zero on a machine that ran gateway sessions all day, and a provider
// with no head had no row at all. One row per provider the gateway serves, keyed by its books key. The status line is
// still a head's: a head's launch names its own key in its status-line command.
package splice.app.control

import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.app.control.api.HeadResolver
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.storage.config.StatePaths
import splice.storage.retired.RetiredHeads
import splice.topology.TopologyStatePaths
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

    /** The by-name lookup the usage readers share: a provider by the key its books are kept under, and the commands a
     *  person removed, whose rows stay under [paths]. */
    fun lookup(
        books: GatewayBooksSource,
        retired: RetiredHeads? = null,
        paths: StatePaths = TopologyStatePaths().current(),
        native: ClaudeLoginPlacesSource = ClaudeLoginPlacesSource { null },
    ): UsageHeadLookup = object : UsageHeadLookup {
        override fun byName(name: String): List<UsageHead> = books().filter { it.key == name }.map { adapt(it, native) }

        override fun retired(name: String): List<UsageHead> = retired?.all().orEmpty()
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

    /** The status line's lookup: a head's launch names its own key (or command) in its status-line command, and the
     *  line it draws is that head's. Key first, then every wrapper-command match. */
    fun statuslineLookup(resolver: HeadResolver): UsageHeadLookup =
        UsageHeadLookup { name -> resolver.headByName(name).map(::adapt) }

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

    private fun adapt(head: ManagedHead): UsageHead = UsageHead(
        key = head.head.key,
        label = head.head.label,
        usage = head.sources.usage,
        warn = UsageHeadWarn(
            warnPct = head.usageWarning.read().warnPct,
            warnTokens5h = head.usageWarning.read().warnTokens5h,
        ),
        sinks = UsageHeadSinks(
            perf = head.sources.perf,
            perfRows = head.sources.perfRows?.let {
                if (head.authSurface.authKind == CLIENT_AUTH_KIND) NativeAccountRows(it) else it
            },
            economics = head.sources.economics,
            accountPool = head.authSurface.accountPool,
        ),
        statusline = UsageHeadStatusline(
            catalog = head.statusline.catalog,
            clientWindows = head.statusline.clientWindows,
            held = head.head.heldSayings,
        ),
        anthropicUpstream = head.authSurface.authKind == CLIENT_AUTH_KIND,
    )
}
