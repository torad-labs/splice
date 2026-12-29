// NEW: 2026-12-15 — the roster timer's half of ModelRosters, moved out of it: when the timer beats and which heads
// each beat asks (RosterRefreshSchedule), and the heads whose endpoint missed, whose new miss ends the timer's sleep
// (EndpointMisses). ModelRosters asks, keeps and says each list; this decides when.
package splice.models.pool

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import splice.core.topology.ProviderConfig
import splice.core.util.ElapsedClock
import splice.models.list.RosterMiss
import splice.upstream.Ticker
import java.util.concurrent.ConcurrentHashMap

// why: a provider release joins every running head within 15 minutes, without polling its endpoint per turn.
private const val REFRESH_INTERVAL_MS = 900_000L

// why: an opted-in endpoint can switch models between launches; only live defaults and local lists need this beat.
private const val LIVE_REFRESH_INTERVAL_MS = 10_000L

/** When the roster timer beats and which heads each beat asks: every head once per refresh interval, local opt-ins
 *  and explicit live defaults on the short beat, and a head whose endpoint did not answer ([missing], a live view of
 *  the heads whose last ask missed at the endpoint) again one short beat after its miss, then twice as long after each
 *  miss that follows, never less often than the refresh would. A local runtime that is down keeps the short beat: the
 *  person starts it when they need it, and asking costs nothing. An endpoint that comes back joins within a beat or
 *  two; one that stays down is asked a handful of times and then once per refresh. A head that asking again cannot
 *  help is not among [missing]: the refresh asks it, and the credential recheck when its credential changes. With
 *  nothing live and nothing missing, the timer sleeps until the refresh, unless a head newly misses
 *  (EndpointMisses). */
public class RosterRefreshSchedule(
    private val providers: Map<String, ProviderConfig>,
    firstModels: Set<String>,
    private val missing: Set<String>,
) {
    private val live = providers.filter { (key, provider) ->
        val followsLive = key in firstModels || provider.isLocal
        followsLive && provider.discovery.enabled(provider) && provider.baseUrl.isNotBlank()
    }
    private var elapsed = 0L
    private val retries = HashMap<String, Retry>()

    /** The next wait: until the refresh, the short beat while a head is followed live, or the soonest retry, whichever
     *  comes first. A head that answered since its miss leaves with its wait; one newly missing starts a beat out. */
    public fun interval(): Long {
        val missed = missed()
        retries.keys.retainAll(missed)
        missed.filterNot(retries::containsKey).forEach { retries[it] = Retry() }
        val untilRefresh = REFRESH_INTERVAL_MS - elapsed
        val beat = if (followed(missed).isEmpty()) untilRefresh else LIVE_REFRESH_INTERVAL_MS
        return minOf(untilRefresh, beat, retries.values.minOfOrNull(Retry::left) ?: untilRefresh).coerceAtLeast(0L)
    }

    /** [slept] has passed and nothing is asked: a sleep a new miss cut short. It counts toward the refresh and every
     *  retry, as a full wait would, so the refresh still lands once per interval. */
    public fun passed(slept: Long) {
        elapsed += slept
        retries.keys.retainAll(missed())
        retries.values.forEach { it.pass(slept) }
    }

    /** The heads to ask once [waited] has passed. A head that answered during the wait (a credential recheck, a turn's
     *  wait) is not asked again. The refresh asks every head, so it counts as each missing head's retry: one that stays
     *  down settles onto the refresh instead of being asked on its own beat as well. */
    public fun next(waited: Long): Map<String, ProviderConfig> {
        passed(waited)
        val refresh = elapsed >= REFRESH_INTERVAL_MS
        val due = retries.filterValues { refresh || it.due }
        due.values.forEach(Retry::asked)
        if (!refresh) return followed(missed()) + providers.filterKeys(due::containsKey)
        elapsed = 0L
        return providers
    }

    /** The live heads the short beat asks: all but the hosted ones among [missed], which their own retries ask. */
    private fun followed(missed: Set<String>): Map<String, ProviderConfig> =
        live.filter { (key, provider) -> provider.isLocal || key !in missed }

    /** The heads whose endpoint missed their last ask, read from [missing] as it stands now. */
    private fun missed(): Set<String> = missing.filterTo(HashSet()) { it in providers }

    /** One missing head's wait before it is asked again: one beat after its first miss, doubled after each ask. */
    private class Retry {
        private var wait = LIVE_REFRESH_INTERVAL_MS
        var left = LIVE_REFRESH_INTERVAL_MS
            private set
        val due: Boolean get() = left <= 0

        fun pass(passed: Long) {
            left -= passed
        }

        fun asked() {
            wait = (wait * 2).coerceAtMost(REFRESH_INTERVAL_MS)
            left = wait
        }
    }
}

/** The heads whose endpoint missed their last ask, which the roster timer asks again sooner (RosterRefreshSchedule),
 *  and the timer's sleep, which a head newly missing ends. Whoever asked records the miss: the timer, the credential
 *  recheck or a turn's wait. Asked outside the timer, a head would otherwise wait for the sleep under way, which runs
 *  to the refresh when nothing is live or missing, before its first retry. */
public class EndpointMisses(private val ticker: Ticker, private val clock: ElapsedClock) {
    private val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val joined = MutableStateFlow(0L)

    /** A live view, read by the schedule as it stands when it picks a wait. */
    public val heads: Set<String> get() = missing

    /** [key]'s last ask fell back for [miss]. Only an endpoint that did not answer is asked again before the refresh;
     *  asked again, the others answer the same way until a credential or splice.toml changes. */
    public fun missed(key: String, miss: RosterMiss) {
        if (miss != RosterMiss.ENDPOINT) {
            missing.remove(key)
        } else if (missing.add(key)) {
            joined.update { it + 1 }
        }
    }

    public fun answered(key: String) {
        missing.remove(key)
    }

    /** How many heads have newly missed so far. Read before the schedule picks a wait from [heads], so a head that
     *  joins after it ends that wait. */
    public fun seen(): Long = joined.value

    /** Sleeps [wait] on the ticker, or less once a head joins after [seen]: the time slept, which is [wait] when the
     *  tick came and the clock's count when a join cut it short, or null once the ticker says no tick will come. */
    public suspend fun sleep(wait: Long, seen: Long): Long? = coroutineScope {
        val started = clock()
        val tick = async { ticker.awaitTick(wait) }
        val join = async { joined.first { it != seen } }
        try {
            select<Long?> {
                tick.onAwait { beat -> if (beat) wait else null }
                join.onAwait { (clock() - started).coerceIn(0L, wait) }
            }
        } finally {
            tick.cancel()
            join.cancel()
        }
    }
}
