// PORT-OF: splice/app/Daemon.kt (assembleHead) @ ed5c868 — invariants unchanged: the outer shell
// of head assembly — builds the three stores, calls the provider dispatch and the two factories
// below, computes apiKeyPresent and forwardClientAuth side by side (both are "what shape is this
// credential" reads of the SAME wired.auth), and assembles the ManagedHead record.
package splice.app.head

import splice.accounts.OWN_SIGN_IN_LABEL
import splice.accounts.order.ACCOUNT_ORDER_FILE
import splice.accounts.order.ACCOUNT_PINS_FILE
import splice.accounts.order.AccountOrderStore
import splice.accounts.order.AccountPinStore
import splice.accounts.pool.HeadAccountPoolSource
import splice.app.control.HeadAuthSurface
import splice.app.control.HeadSources
import splice.app.control.ManagedHead
import splice.app.control.StatuslineContext
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.app.control.kept.CodeModeLiveStores
import splice.app.head.books.AssembledRoute
import splice.app.head.books.BooksQuota
import splice.app.head.books.ProviderAccountMembership
import splice.app.head.books.ProviderBooks
import splice.app.head.books.ProviderStores
import splice.app.head.books.QuotaPollSeams
import splice.app.head.books.SharedHoldMigration
import splice.app.head.books.SharedPool
import splice.app.head.books.SharedPools
import splice.app.head.route.RouteScope
import splice.app.provider.ProviderAssembly
import splice.app.provider.ProviderBuild
import splice.auth.HeadAccountPools
import splice.auth.ProviderHoldFiles
import splice.auth.Wired
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.core.auth.ClientAuthProvider
import splice.core.config.Knob
import splice.core.head.Head
import splice.core.model.TurnPrice
import splice.core.perf.KeptHistory
import splice.core.topology.DialectWires
import splice.core.util.LogSink
import splice.diagnostics.logs.LogFileSource
import splice.head.turn.SessionFallbacks
import splice.head.usage.CredentialQuotaFiles
import splice.launch.LaunchSpec
import splice.oauth.AuthHttpClientFactory
import splice.storage.config.StatePaths
import splice.usage.quota.QuotaPoller
import splice.usage.quota.QuotaProbes
import splice.usage.sources.CompactStatsSource
import splice.usage.sources.EconomicsStoreSource
import splice.usage.sources.PerfStatsSource
import splice.usage.sources.UsageStoreSource

internal class ManagedHeadFactory(
    private val statePaths: StatePaths,
    private val providerAssembly: ProviderAssembly,
    private val serving: HeadServing,
    private val launchSpecFactory: LaunchSpecFactory,
    private val log: LogSink,
    private val quotaSeams: QuotaPollSeams,
    /** The head's turn history: the rows every store folds from, and the window they are kept
     *  under, which [splice.usage.sources.PerfSourceFiles] reads live. */
    private val perfSources: splice.usage.sources.PerfSourceFiles = splice.usage.sources.PerfSourceFiles(statePaths),
    sessionFallbacks: SessionFallbacks = SessionFallbacks { null },
    traceStores: HeadTraceStores = HeadTraceStores(statePaths),
    probes: QuotaProbes? = null,
    /** True while a part of splice.toml is off (HeadKeptFiles). */
    keepsFiles: Boolean = false,
) {
    private val quotaProbes = probes ?: QuotaProbes(AuthHttpClientFactory().create())
    private val accountPools = HeadAccountPools(HeadAccountPools.EvidenceLoadFactory(quotaSeams::evidenceLoads))
    private val accountOrders = AccountOrderStore(statePaths.stateDir.resolve(ACCOUNT_ORDER_FILE))
    private val accountPins = AccountPinStore(statePaths.stateDir.resolve(ACCOUNT_PINS_FILE))
    private val providerHolds = ProviderHoldFiles(statePaths, log)
    private val providerStores = ProviderStores(
        statePaths,
        log,
        perfSources,
        accountPools,
        sessionFallbacks,
        traceStores,
    )
    private val keptFiles = HeadKeptFiles(
        statePaths,
        log,
        object : CodeModeLiveStores {
            override fun open(): Map<String, CodeModeKeptStore> = providerAssembly.codeModeControls.keptStores()
        },
        keepsFiles,
    )

    /** Pool evidence owns only the daemon lifetime, and is settled after every head has drained. */
    fun closeEvidenceLoads() = quotaSeams.closeEvidenceLoads()

    /** The books each persisted key accounts into, built for the first route that asks and the same books for every
     *  other: a legacy head and the gateway's runtime for the same provider are two routes over one set (ProviderBooks). */
    private val books = java.util.concurrent.ConcurrentHashMap<String, ProviderBooks>()

    /** What the control plane reads each key's books by, built once per key like the books: a head and the gateway's
     *  route over one key read one set, and an economics read that backfills the store has one owner. */
    private val readers = java.util.concurrent.ConcurrentHashMap<String, HeadSources>()

    /** Shared live account pools, quota trackers, holds, cooldowns and pollers keyed by provider + credential owners,
     *  so a legacy head and the gateway's provider runtime over the same accounts share one live pool while keeping
     *  their per-key usage/perf/economics books separate. */
    private val sharedPools = SharedPools(SharedHoldMigration(providerHolds), accountOrders, accountPins)

    /** The keys whose kept files have been swept this daemon life, once each, before the first provider is built. */
    private val swept = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sweptTraces = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The books of [ctx]'s persisted identity. A key asked for under another provider than the one its books belong to
     *  is another identity, and answering it with these books would write two providers' hours into one file. */
    internal fun booksOf(ctx: ProviderBuild, wired: Wired): ProviderBooks {
        val found = books.computeIfAbsent(ctx.key) { buildBooks(ctx, wired) }
        check(found.provider == ctx.head.provider) {
            "the books of ${ctx.key} belong to ${found.provider}, not ${ctx.head.provider}"
        }
        return found
    }

    /** The books [ctx]'s first route builds: the quota trackers (one per account, and the primary), the stores that read
     *  them, the pollers that fill them and the kept compaction answers. */
    private fun buildBooks(ctx: ProviderBuild, wired: Wired): ProviderBooks {
        val poolKey = sharedPools.keyFor(ctx, wired, providerAssembly.claudeCanonicalKey(ctx.key))
        var firstStores: HeadStores? = null
        val shared = if (poolKey != null) {
            val (found, created) = sharedPools.resolve(poolKey) {
                buildSharedPool(ctx, wired).also { firstStores = it.first }.second
            }
            if (!created) sharedPools.attach(found, ctx.key)
            found
        } else {
            buildSharedPool(ctx, wired).also { firstStores = it.first }.second
        }
        quotaSeams.primaryWired(shared.quota.primary)
        val stores = firstStores ?: providerStores.headStoresOf(ctx, shared)
        return ProviderBooks(
            ctx.head.provider,
            stores,
            shared.quota,
            providerStores.recordings(ctx),
        )
    }

    private fun buildSharedPool(ctx: ProviderBuild, wired: Wired): Pair<HeadStores, SharedPool> {
        val key = ctx.key
        val primaryCredential = if (wired.auth is ClientAuthProvider) {
            CredentialQuotaFiles(statePaths.quotaFile(key), log)
        } else {
            null
        }
        val accountQuotas = providerStores.accountQuotas(key, wired, primaryCredential)
        val primaryQuota = wired.accounts.singleOrNull { it.primary && it.nativePlace == null }
            ?.let { accountQuotas.getValue(it.label) }
            ?: providerStores.ownQuota(key, primaryCredential)
        val polling = quotaSeams.pollingFor(ctx, quotaProbes)
        val quota = BooksQuota(primaryQuota, accountQuotas, polling)
        val holds = providerHolds.forPool(key, wired)
        val pool = accountPools.build(wired, accountQuotas, holds, primaryQuota) { owner ->
            if (wired.auth is ClientAuthProvider) {
                accountQuotas.putIfAbsent(OWN_SIGN_IN_LABEL, primaryQuota)
                HeadAccountMembership(key, wired, owner, quota, providerAssembly, providerHolds, sharedPools)
            } else {
                wired.accountSource?.let { source ->
                    ProviderAccountMembership(ctx, source, owner, quota, providerStores, sharedPools, log)
                }
            }
        }
        sharedPools.prepare(key, wired, pool, accountQuotas)
        val membership = pool?.membershipRefresh as? HeadAccountMembership
        val shared = SharedPool(key, pool, quota, membership, sharedPools.cooldownsFor(key))
        val stores = providerStores.headStoresOf(ctx, shared)
        polling.start(wired, stores)
        membership?.bind()
        return stores to shared
    }

    /** Sweep each stored identity once. Each route gets its own provider, but shares the books and
     *  live pool of the same identity, including when a listener and a gateway route coexist. */
    private fun prepare(ctx: ProviderBuild, traceWritten: String?, traceKey: String = ctx.key): PreparedProvider {
        if (swept.add(ctx.key)) keptFiles.booksAtStart(ctx.key, codeMode = ctx.providerCfg.codeModeEnabled)
        if (sweptTraces.add(traceKey)) keptFiles.traceAtStart(traceKey, ctx.cfg.trace, traceWritten)
        val wired = providerAssembly.buildProvider(ctx)
        val shared = booksOf(ctx, wired)
        (shared.stores.accounts.pool?.membershipRefresh as? ProviderAccountMembership)?.watch(wired.accountSource)
        sharedPools.bindRoute(shared)
        val owned = books.computeIfAbsent(traceKey) {
            providerStores.withTrace(shared, traceKey, ctx)
        }
        return PreparedProvider(wired, owned)
    }

    internal fun assembleRoute(
        ctx: ProviderBuild,
        layer: String,
        traceKey: String = ctx.key,
    ): AssembledRoute {
        val prepared = prepare(ctx, ctx.providerCfg.overrides[Knob.TRACE.key], traceKey)
        val scope = RouteScope(layer, prepared.forwardClientAuth)
        val shared = prepared.books
        val sources = sourcesFor(ctx.key, shared.stores, shared.quota.pollers, TurnPrice(ctx.catalog), perfSources.kept)
        val runtime = serving.runtimeFor(ctx, prepared, scope)
        return AssembledRoute(prepared, runtime, sources, accountPools.source(shared.stores.accounts.pool))
    }

    internal fun assembleHead(ctx: ProviderBuild, controlPort: Int): ManagedHead {
        val prepared = prepare(ctx, ctx.listener.overrides[Knob.TRACE.key])
        val server = serving.observedHead(ctx, prepared)
        val launch = launchSpecFactory.launchSpecFor(ctx, controlPort, prepared.forwardClientAuth)
        return managed(ctx, prepared, server, launch)
    }

    /** The control plane's record of one route over [shared]: [head] is what its acts reach, and [launchSpec] the
     *  command that starts Claude Code on it, where it has one. control-acts-by-provider: a provider the gateway serves
     *  with no head is recorded over its runtime and the same credential, pool and books a head of it would have, with
     *  no launcher: a person reaches a provider through plain `claude`, never a command of its own. */
    internal fun managed(
        ctx: ProviderBuild,
        prepared: PreparedProvider,
        head: Head,
        launchSpec: LaunchSpec?,
    ): ManagedHead {
        val key = ctx.key
        val wired = prepared.wired
        val shared = prepared.books
        val stores = shared.stores
        return ManagedHead(
            head = head,
            auth = wired.auth,
            sources = sourcesFor(key, stores, shared.quota.pollers, TurnPrice(ctx.catalog), perfSources.kept),
            usageWarning = UsageWarningSource {
                ctx.cfg.current().let { UsageWarning(warnPct = it.usageWarnPct, warnTokens5h = it.usageWarnTokens5h) }
            },
            authSurface = HeadAuthSurface(
                authKind = ctx.providerCfg.auth.kind,
                dialect = DialectWires.name(ctx.providerCfg.dialect),
                keyPresence = prepared.keyPresence(),
                accountPool = accountPoolSource(key, wired, shared),
                accountAuth = accountPools.authSource(wired),
                plans = stores.telemetry.economics.plans,
            ),
            launchSpec = launchSpec,
            statusline = StatuslineContext(catalog = ctx.catalog, clientWindows = stores.clientWindows),
        )
    }

    private fun accountPoolSource(key: String, wired: Wired, shared: ProviderBooks): HeadAccountPoolSource? {
        val pool = shared.stores.accounts.pool
        val (policyKey, ownsPolicy) = sharedPools.claimPolicyOwner(pool, key)
        val limitResets = shared.quota.polling
            .limitResets(wired, log, statePaths.stateDir.resolve("$key-unconfirmed-resets.json"))
        return if (ownsPolicy) {
            accountPools.source(pool, policyKey, accountOrders, accountPins, limitResets)
        } else {
            accountPools.sharedSource(pool, policyKey, accountOrders, accountPins, limitResets)
        }
    }

    private fun sourcesFor(
        key: String,
        stores: HeadStores,
        quotaPollers: List<QuotaPoller>,
        price: TurnPrice,
        /** The same window the store trims by, so the hours it backfills reach as far as the ones
         *  it keeps. Left at its default, an install that keeps 90 days or forever rebuilt only 35. */
        kept: KeptHistory,
    ): HeadSources {
        val sources = readers.computeIfAbsent(key) {
            val perfRows = perfSources.rowsFor(key)
            HeadSources(
                usage = UsageStoreSource(stores.usageStore, stores.quota, quotaPollers),
                compact = CompactStatsSource(stores.telemetry.compactStats),
                logs = LogFileSource(statePaths.logsDir.resolve("daemon.log"), "[$key]"),
                perf = PerfStatsSource(stores.telemetry.perfStats),
                perfRows = perfRows,
                economics = EconomicsStoreSource(stores.telemetry.economics, perfRows, price, kept),
                trace = stores.trace?.recording,
            )
        }
        val trace = stores.trace?.recording
        return if (sources.trace === trace) sources else sources.copy(trace = trace)
    }
}
