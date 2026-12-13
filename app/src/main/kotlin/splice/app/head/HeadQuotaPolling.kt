// NEW: quota polling follows live membership, borrowing the daemon's existing poller creation and lifetime.
package splice.app.head

import splice.accounts.order.AccountOrderStore
import splice.accounts.pool.HeadAccountResetSource
import splice.app.auth.claude.ClaudeLimitResets
import splice.app.auth.claude.ClaudeNativeQuota
import splice.app.auth.claude.OWN_SIGN_IN_LABEL
import splice.app.head.books.SharedPools
import splice.app.head.books.StartQuotaPoller
import splice.app.provider.ProviderAssembly
import splice.app.provider.ProviderBuild
import splice.app.provider.Wired
import splice.app.provider.WiredAccount
import splice.app.provider.WiredAccountsRead
import splice.core.auth.AuthProvider
import splice.core.auth.ClientAuthProvider
import splice.core.usage.QuotaReadFailures
import splice.core.util.LogSink
import splice.head.usage.QuotaTracker
import splice.provider.muse.MuseAuthProvider
import splice.usage.quota.ClientUserAgent
import splice.usage.quota.QuotaIntervalMs
import splice.usage.quota.QuotaPoller
import splice.usage.quota.QuotaProbes
import splice.usage.quota.QuotaReadWatch
import splice.usage.quota.UsageFields
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal class HeadQuotaPolling(
    private val ctx: ProviderBuild,
    private val probes: QuotaProbes,
    private val startQuotaPoller: StartQuotaPoller,
    private val clientUserAgent: ClientUserAgent,
    private val orders: AccountOrderStore,
    /** Where each login's failed limits read is kept for /api/accounts (Accounts' "Not read" reason). */
    private val failures: QuotaReadFailures = QuotaReadFailures(),
    private val sharedPools: SharedPools? = null,
) : LoginReadAgain {
    private val held = ConcurrentHashMap<String, QuotaPoller>()
    private val owners = ConcurrentHashMap<String, AuthProvider>()
    private val live = CopyOnWriteArrayList<QuotaPoller>()
    val pollers: List<QuotaPoller> get() = live
    internal var membership: HeadAccountMembership? = null
        private set

    fun start(
        wired: Wired,
        stores: HeadStores,
        trackers: MutableMap<String, QuotaTracker>,
        assembly: ProviderAssembly,
        holds: ProviderHoldFiles,
    ): List<QuotaPoller> {
        if (wired.accounts.isEmpty()) {
            startAccount(wired.auth, stores.quota, label = null)?.let {
                held["primary"] = it
                owners["primary"] = wired.auth
                live.add(it)
            }
        } else {
            update(wired.accounts, stores.accounts.quotas)
        }
        if (wired.auth is ClientAuthProvider) {
            stores.accounts.pool?.let { pool ->
                trackers.putIfAbsent(OWN_SIGN_IN_LABEL, stores.quota)
                membership = HeadAccountMembership(ctx, wired, pool, trackers, assembly, holds, orders).also {
                    it.bind(this, sharedPools)
                }
            }
        }
        return pollers
    }

    override suspend fun readAgain(label: String): Boolean = held[label]?.readNow() != null

    /** The limit resets of this head's Claude logins, spent only on a person's word (Nov 13, 2026). */
    fun limitResets(wired: Wired, log: LogSink): HeadAccountResetSource {
        val client = ClaudeLimitResets(clientUserAgent, log)
        return HeadLimitResets(ctx.key, WiredAccountsRead { wired.liveAccounts }, this, client, log)
    }

    fun remove(label: String) {
        owners.remove(label)
        held.remove(label)?.let {
            it.stop()
            live.remove(it)
        }
    }

    fun update(accounts: List<WiredAccount>, trackers: Map<String, QuotaTracker>) {
        val labels = accounts.map(WiredAccount::label).toSet()
        held.keys.filter { it !in labels }.forEach(::remove)
        accounts.filter { owners[it.label] != null && owners[it.label] !== it.auth }.forEach { remove(it.label) }
        accounts.filter { !held.containsKey(it.label) }.forEach { account ->
            val nativeQuota = account.quota.read as? ClaudeNativeQuota
            startAccount(account.auth, trackers.getValue(account.label), account.label, nativeQuota)?.let {
                held[account.label] = it
                owners[account.label] = account.auth
                live.add(it)
            }
        }
    }

    private fun startAccount(
        auth: AuthProvider,
        tracker: QuotaTracker,
        label: String?,
        native: ClaudeNativeQuota? = null,
    ): QuotaPoller? {
        if (ctx.cfg.quotaPollOff) return null
        // Read at every wait, off this head's own config as it stands then: an operator who slows a provider's
        // polling is obeyed by the next wait rather than the next restart. ConfigCoercion floors it at 30 s.
        val intervalMs = QuotaIntervalMs { ctx.cfg.current().quotaPollIntervalMs }
        val usageFields = (auth as? MuseAuthProvider)?.let { muse -> UsageFields { muse.usageFields() } }
        val probe = native?.probe(probes, ctx.providerCfg.auth.kind, ctx.providerCfg.baseUrl, clientUserAgent)
            ?: probes.forHead(
                ctx.providerCfg.auth.kind,
                ctx.providerCfg.baseUrl,
                auth,
                usageFields,
                clientUserAgent,
            ) ?: return null
        return startQuotaPoller(ctx.key, QuotaReadWatch(probe, failures.outcome(ctx.key, label)), tracker, intervalMs)
    }
}
