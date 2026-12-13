package splice.app.head.books

import kotlinx.coroutines.CoroutineScope
import splice.accounts.order.AccountOrderStore
import splice.app.head.HeadQuotaPolling
import splice.app.provider.ProviderBuild
import splice.core.usage.QuotaReadFailures
import splice.core.util.LogSink
import splice.head.usage.QuotaTracker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.AccountEvidenceLoads
import splice.usage.quota.ClientUserAgent
import splice.usage.quota.QuotaCadence
import splice.usage.quota.QuotaIntervalMs
import splice.usage.quota.QuotaPoller
import splice.usage.quota.QuotaProbe
import splice.usage.quota.QuotaProbes
import splice.usage.quota.QuotaSnapshotSink

internal fun interface StartQuotaPoller {
    operator fun invoke(
        head: String,
        probe: QuotaProbe,
        tracker: QuotaTracker,
        intervalMs: QuotaIntervalMs,
    ): QuotaPoller?
}

/** Observes the primary quota tracker at assembly so a test can see which tracker was wired.
 *  The production body is a no-op and nothing in production consumes the callback — unlike
 *  [StartQuotaPoller], whose default starts a real [QuotaPoller]. */
internal fun interface OnPrimaryQuota {
    operator fun invoke(tracker: QuotaTracker)
}

/** What a head's quota polling is wired with: the poller starter, the primary-tracker observer and the Claude Code
 *  User-Agent the probes present, which is the one this daemon's client was seen sending (null until a client
 *  has sent a turn, and a Claude head's probe then sends none). [probeScope] is the daemon's OWN scope, the same
 *  instance ProviderAssembly prefetches on, so the pollers end with Daemon.stop() like every other background probe. */
internal class QuotaPollSeams(
    private val probeScope: CoroutineScope,
    log: LogSink,
    private val startQuotaPoller: StartQuotaPoller = StartQuotaPoller { head, probe, tracker, intervalMs ->
        QuotaPoller(
            probeScope,
            head,
            probe,
            QuotaSnapshotSink(tracker::record),
            log,
            cadence = QuotaCadence(intervalMs = intervalMs),
        )
            .also { it.start() }
    },
    private val onPrimaryQuota: OnPrimaryQuota = OnPrimaryQuota { _ -> },
    private val clientUserAgent: ClientUserAgent = ClientUserAgent { null },
    /** The daemon's record of failed limits reads, which /api/accounts reads beside each login. */
    private val readFailures: QuotaReadFailures = QuotaReadFailures(),
) {
    fun primaryWired(tracker: QuotaTracker) {
        onPrimaryQuota(tracker)
    }

    /** Account evidence shares the daemon-owned background lifetime, not an individual request. */
    private val evidenceReaders = java.util.concurrent.ConcurrentLinkedQueue<AccountEvidenceLoads>()

    fun evidenceLoads(): AccountEvidenceLoads = AccountEvidenceLoads(
        probeScope,
        ProcessDispatchers().io(),
        heap = splice.upstream.memory.JvmHeap.budget,
    ).also(evidenceReaders::add)

    /** Permanent daemon retirement, never a reversible stop of a reusable managed head. */
    fun closeEvidenceLoads() {
        while (true) {
            val reader: AccountEvidenceLoads = evidenceReaders.poll() ?: return
            reader.close()
        }
    }

    fun pollingFor(
        ctx: ProviderBuild,
        probes: QuotaProbes,
        orders: AccountOrderStore,
        sharedPools: SharedPools? = null,
    ): HeadQuotaPolling =
        HeadQuotaPolling(ctx, probes, startQuotaPoller, clientUserAgent, orders, readFailures, sharedPools)
}
