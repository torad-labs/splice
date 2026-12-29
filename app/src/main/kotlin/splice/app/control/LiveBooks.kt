// NEW: Dec 24, 2026 — the books the sessions and history readers read. They read the heads' alone, so on an install
// with no heads a door session had no account, turns or ending, no limit ever released it, and deleting history left
// the providers' session totals standing.
package splice.app.control

import splice.accounts.pool.HeadAccountPoolSource
import splice.storage.model.ClientWindows
import splice.usage.sources.PerfStatsSource

/** The stores the turns booked under [key] are written into, and the logins those turns run on. [provider] is the
 *  provider in splice.toml the gateway runs on these books, null for books only a head writes. */
internal data class LiveBook(
    val key: String,
    val provider: String?,
    val sources: HeadSources,
    val authKind: String?,
    val accounts: HeadAccountPoolSource?,
    val windows: ClientWindows?,
) {
    val perf: PerfStatsSource? get() = sources.perf as? PerfStatsSource
}

/** Every key a turn is booked under, a head's or a gateway provider's. A head and a provider of one key write one set
 *  of stores (ProviderStores), so that key is here once. Read at call time: heads join while splice runs, and the
 *  providers serve only once the door opens. */
internal class LiveBooks(private val heads: Map<String, ManagedHead>, ports: ObservationPorts) {
    private val served = UsageHeadAdapter.consoleBooks(ports)

    fun all(): Map<String, LiveBook> {
        val providers = served().associate {
            it.key to LiveBook(it.key, it.provider, it.sources, it.billing.authKind, it.accounts, it.clientWindows)
        }
        return providers + heads.mapValues { (key, head) ->
            val auth = head.authSurface
            LiveBook(
                key,
                providers[key]?.provider,
                head.sources,
                auth.authKind,
                auth.accountPool,
                head.statusline.clientWindows,
            )
        }
    }

    /** The provider that ran [session]'s newest request on the gateway. A door session names no head: each turn runs on
     *  the provider of the model it names. Null for a session the gateway has served nothing. */
    fun servedBy(session: String): LiveBook? = all().values
        .filter { it.provider != null }
        .mapNotNull { book -> book.perf?.sessionEndings?.endingFor(session)?.let { book to it.ts } }
        .maxByOrNull { (_, ts) -> ts }
        ?.first
}
