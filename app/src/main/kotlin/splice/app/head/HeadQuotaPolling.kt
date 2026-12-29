// NEW: quota polling follows live membership, borrowing the daemon's existing poller creation and lifetime.
package splice.app.head

import splice.accounts.pool.HeadAccountResetSource
import splice.app.head.books.StartQuotaPoller
import splice.app.provider.ProviderBuild
import splice.auth.AccountPollers
import splice.auth.Wired
import splice.auth.WiredAccount
import splice.auth.WiredAccountsRead
import splice.auth.claude.ClaudeLimitResets
import splice.auth.claude.ClaudeNativeQuota
import splice.auth.claude.HeadLimitResets
import splice.auth.claude.UnconfirmedSpends
import splice.core.auth.AuthProvider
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
import java.nio.file.Path

internal class HeadQuotaPolling(
    private val ctx: ProviderBuild,
    private val probes: QuotaProbes,
    private val startQuotaPoller: StartQuotaPoller,
    private val clientUserAgent: ClientUserAgent,
    /** Where each login's failed limits read is kept for /api/accounts (Accounts' "Not read" reason). */
    private val failures: QuotaReadFailures = QuotaReadFailures(),
) {
    private val accounts = AccountPollers(AccountPollers.Start(::startAccount))
    val pollers: List<QuotaPoller> get() = accounts.pollers

    fun start(wired: Wired, stores: HeadStores) {
        if (wired.accounts.isEmpty()) {
            accounts.primary(wired.auth, stores.quota)
        } else {
            update(wired.accounts, stores.accounts.quotas)
        }
    }

    /** The limit resets of this head's Claude logins, spent only on a person's word (Nov 13, 2026). Those not yet
     *  confirmed are kept in [unconfirmed]. */
    fun limitResets(wired: Wired, log: LogSink, unconfirmed: Path): HeadAccountResetSource {
        val client = ClaudeLimitResets(clientUserAgent, log, UnconfirmedSpends(unconfirmed))
        return HeadLimitResets(ctx.key, WiredAccountsRead { wired.liveAccounts }, accounts, client, log)
    }

    fun remove(label: String) = accounts.remove(label)

    fun update(current: List<WiredAccount>, trackers: Map<String, QuotaTracker>) = accounts.update(current, trackers)

    private fun startAccount(
        auth: AuthProvider,
        tracker: QuotaTracker,
        label: String?,
        native: ClaudeNativeQuota?,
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
