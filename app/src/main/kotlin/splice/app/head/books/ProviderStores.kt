package splice.app.head.books

import splice.accounts.pool.HeadAccountPoolSource
import splice.app.head.HeadAccountPools
import splice.app.head.HeadAccountStores
import splice.app.head.HeadStores
import splice.app.head.HeadTelemetryStores
import splice.app.head.HeadTraceStores
import splice.app.provider.ProviderBuild
import splice.app.provider.Wired
import splice.app.provider.WiredAccount
import splice.app.sources.PerfSourceFiles
import splice.core.model.TurnPrice
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.util.LogSink
import splice.head.compact.CompactStats
import splice.head.compact.FileCompactionRecordings
import splice.head.compact.KeepingRecordings
import splice.head.perf.PerfStats
import splice.head.perf.SessionTotals
import splice.head.turn.SessionFallbacks
import splice.head.usage.AccountOnPlan
import splice.head.usage.CredentialQuotaListener
import splice.head.usage.EconomicsStore
import splice.head.usage.QuotaAccountFiles
import splice.head.usage.QuotaHistory
import splice.head.usage.QuotaHooks
import splice.head.usage.QuotaTracker
import splice.head.usage.UsageStore
import splice.provider.codex.CodexQuotaHeaderFamily
import splice.storage.config.StatePaths
import splice.storage.model.ClientWindows
import splice.usage.AccountPlanLookup
import splice.usage.HeadQuotaPlan
import splice.usage.UsageBilling

// why: the name a head's own sign-in goes by wherever a reading names its login (QuotaAccount.label), for the
// history line of a head that wired no account of its own.
private const val HISTORY_OWN_LOGIN = "primary"

/** Per-identity stores follow a route's persisted key, not the shared login pool's key. */
internal class ProviderStores(
    private val statePaths: StatePaths,
    private val log: LogSink,
    private val perfSources: PerfSourceFiles,
    private val accountPools: HeadAccountPools,
    private val sessionFallbacks: SessionFallbacks,
    private val traceStores: HeadTraceStores = HeadTraceStores(statePaths),
) {
    /** A route that owns a different trace namespace still spends from exactly the same books. */
    fun withTrace(books: ProviderBooks, key: String, ctx: ProviderBuild): ProviderBooks {
        val trace = traceStores.forHead(key, ctx.cfg)
        return books.copy(stores = books.stores.copy(trace = trace))
    }

    /** Who covers a request on this command's accounts: its credential says subscription or key, and its pool and quota
     *  say which accounts have a plan. The one answer the rollup, the rebuilt hours and the pages share. */
    private fun planLookup(ctx: ProviderBuild, pool: HeadAccountPoolSource?, quota: QuotaTracker): AccountPlanLookup {
        val auth = AuthKindRegistry.from(ctx.providerCfg.auth.kind)
        val kind = if (auth?.isOAuth == true || auth == AuthKind.Client) UsageBilling.SUBSCRIPTION else null
        return AccountPlanLookup(kind, pool, HeadQuotaPlan { quota.snapshot()?.plan })
    }

    fun headStoresOf(ctx: ProviderBuild, shared: SharedPool): HeadStores = HeadStores(
        usageStore = statePaths.usageFile(ctx.key).let { usageFile ->
            UsageStore(
                usageFile,
                statePaths.ratelimitFile(ctx.key),
                seedUsageFile = statePaths.usageFile(shared.ownerKey).takeIf { it != usageFile },
            )
        },
        telemetry = HeadTelemetryStores(
            compactStats = CompactStats(statePaths.compactStatsFile(ctx.key)),
            // V4-133's archive, wired: a generation the 64 MB rotate retires is kept for the
            // person's history window instead of discarded. The window is the SAME one the economics
            // store below trims against: one setting, two files (Settings > Your data, Oct 10, 2026).
            // The archive stays wired even for a window that keeps nothing, because a head that rolls
            // 64 MB during the day would otherwise discard the turns today's budget reads; the sweep
            // drops those generations at midnight instead.
            perfStats = PerfStats(
                statePaths.perfStatsFile(ctx.key),
                archiveDir = statePaths.perfArchiveDir,
                kept = perfSources.kept,
                // V4-244: each session's running total, fed by the rows this store appends and priced at
                // each row's own model's card, against the same catalog the economics store uses.
                totals = SessionTotals(statePaths.sessionTotalsFile(ctx.key), TurnPrice(ctx.catalog)),
            ),
            // V4-221: each turn priced at its own model's card, against the same catalog the budget uses.
            economics = EconomicsStore(
                statePaths.economicsFile(ctx.key),
                TurnPrice(ctx.catalog),
                kept = perfSources.kept,
                plans = planLookup(ctx, accountPools.source(shared.pool), shared.primaryQuota)
                    .let { lookup -> AccountOnPlan { lookup.covers(it) } },
            ),
        ),
        quota = shared.primaryQuota,
        accounts = HeadAccountStores(
            pool = shared.pool,
            quotas = shared.accountQuotas,
            fallbacks = sessionFallbacks,
            upstreamCooldowns = shared.cooldowns,
        ),
        clientWindows = ClientWindows(store = statePaths.clientWindowsFile(ctx.key), log = log),
        trace = traceStores.forHead(ctx.key, ctx.cfg),
        providerHold = shared.cooldowns.store,
    )

    /** V4-216: the head's kept compaction answers. Not in [HeadStores]: only the head reads them, no
     *  control-plane adapter, so there is no second holder that must share the instance. */
    fun recordings(ctx: ProviderBuild): FileCompactionRecordings =
        FileCompactionRecordings(
            statePaths.compactionRecordingsDir(ctx.key),
            log,
            keeping = KeepingRecordings { ctx.cfg.current().keepCompactionSummaries },
        )

    /** The tracker of a head that wired no account of its own: its readings and their history sit under the head. */
    fun ownQuota(
        key: String,
        credentialListener: CredentialQuotaListener? = null,
    ): QuotaTracker = QuotaTracker(
        statePaths.quotaFile(key),
        extraFamily = CodexQuotaHeaderFamily(),
        history = QuotaHistory(statePaths.quotaFile(key), HISTORY_OWN_LOGIN),
        hooks = QuotaHooks(credentialListener = credentialListener),
    )

    /** The primary's snapshot stays where every install before 0.4.0 wrote it (per HEAD, under the
     *  state dir): an upgrade boots with its windows intact, and two heads of one kind never share a
     *  file. Labeled accounts persist next to their credential. Each reading also names the account its credential
     *  proves (Codex), and that account keeps its own copy beside the head's file (`codex-quota-<ref>.json`), so a
     *  sign-in moved to another account no longer overwrites the first one's windows with no name (Oct 15, 2026). */
    fun accountQuotas(
        key: String,
        wired: Wired,
        primaryCredential: CredentialQuotaListener? = null,
    ): MutableMap<String, QuotaTracker> =
        wired.accounts.associateTo(java.util.concurrent.ConcurrentHashMap()) { account ->
            val override = primaryCredential?.takeIf { account.primary && account.nativePlace == null }
            account.label to accountQuota(key, account, override)
        }

    /** The tracker for one login of [key]'s books, named and stored as [accountQuotas] stores it. */
    fun accountQuota(
        key: String,
        account: WiredAccount,
        credentialListener: CredentialQuotaListener? = null,
    ): QuotaTracker {
        val file = if (account.primary && account.nativePlace == null) statePaths.quotaFile(key) else account.quota.file
        val named = QuotaAccountFiles(statePaths.quotaFile(key), account.label, account.auth)
        // Every login of the head writes its changes to the head's one history file, under its own name.
        val history = QuotaHistory(statePaths.quotaFile(key), account.label)
        return QuotaTracker(
            file,
            extraFamily = CodexQuotaHeaderFamily(),
            accounts = named,
            history = history,
            hooks = QuotaHooks(
                credentialListener = credentialListener
                    ?: account.quota.read as? splice.head.usage.CredentialQuotaListener,
            ),
        )
    }
}
