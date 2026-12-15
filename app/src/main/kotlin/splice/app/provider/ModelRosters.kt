// NEW: 2026-09-22 — every head's discovered models, asked at daemon start and refreshed every 15 minutes
// (V4-440), so its catalog offers what the provider serves rather than only splice.toml's rows.
// The daemon owns the refresh scope; a failed refresh retains the last live answer, and a head whose endpoint did not
// answer is asked again on the short beat, waiting twice as long after each miss, until it answers or its waits reach
// the refresh interval (RosterRefreshSchedule).
//
// A NEW SIGN-IN IS ASKED AT ONCE (fix 3, 2026-10-27). Setup restarts the daemon before it signs in, so the list
// asked at the start had no credential, and code mode, which that list marks, waited up to an hour. Sign-in never
// calls the daemon (it runs before the daemon is up as often as after), so each head's list records a one-way key
// of the credential it was asked with: a sign-in's token, or an api-key head's key. The credential is reread on a
// short beat and again as each turn arrives, and a changed one is asked at once, so the turn sent the moment after
// a sign-in, or after a key is set in the console, already runs on that credential's list.
//
// NEVER BELOW THE STATUS QUO. Every head is asked at once, each bounded by [DISCOVERY_DEADLINE], and no
// failure stops a head from starting: an endpoint that does not answer is replaced by the list it
// published last (RosterCache), and with neither the head boots on splice.toml's rows exactly as it did
// before discovery existed. One daemon.log line per head says which of the three happened.
//
// EVERY START ASKS (Nov 20, 2026). From #525 (Nov 13) a start began with a list kept within two hours and asked again
// in the background, so the model catalog a start publishes (PublishedCatalog) described the last daemon's lists, not
// what the providers serve now. A start asks every provider again, bounded as above, before the catalog is built.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.DaemonBoundary
import splice.app.auth.HeadModelsSource
import splice.app.logStamp
import splice.core.config.StatePaths
import splice.core.model.DiscoveredModel
import splice.core.model.DiscoveredRoster
import splice.core.model.HeadDiscoveredModels
import splice.core.topology.ProviderConfig
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.models.discovery.Discovery
import splice.models.discovery.KeptRoster
import splice.models.discovery.RosterCache
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// why: the whole wait a vendor can add to a daemon start. ModelsHttp bounds a RESPONSE at 10s but sets
// no connect timeout, so a black-holed SYN would otherwise hold the start for the kernel's TCP retry
// budget (about two minutes); 10s matches the response bound, and every head is asked at once, so ten
// providers cost one wait, not ten.
private val DISCOVERY_DEADLINE: Duration = 10.seconds
private const val NONE_KEPT = "no list was kept, so the picker is splice.toml's rows"

// why: a provider release joins every running head within 15 minutes, without polling its endpoint per turn.
private const val REFRESH_INTERVAL_MS = 900_000L

// why: an opted-in endpoint can switch models between launches; only live defaults and local lists need this beat.
private const val LIVE_REFRESH_INTERVAL_MS = 10_000L

// why: a sign-in or a key lands as a file the daemon is never told about, so each head's credential is reread on this
// beat. A reread is one small file read per head, or a few per added Claude account for a head that forwards the
// caller's own login (AddedLoginHeaders.watched), and two seconds is less than a person takes from a sign-in to a
// first prompt. A turn does not wait for the beat: it rereads its head's credential as it arrives (awaitCurrent).
private const val CREDENTIAL_RECHECK_MS = 2_000L

/** What a head's list was asked with when it presented no credential, and when its credential could not be read.
 *  Neither is a credential key, which is hex. */
private const val NO_CREDENTIAL = "none"
private const val CREDENTIAL_UNREADABLE = "unreadable"

/** When the roster timer beats and which heads each beat asks: every head once per refresh interval, local opt-ins
 *  and explicit live defaults on the short beat, and a head whose endpoint did not answer ([missing], a live view of
 *  the heads whose last ask fell back) again one short beat after its miss, then twice as long after each miss that
 *  follows, never less often than the refresh would. An endpoint that comes back joins within a beat or two; one that
 *  stays down is asked a handful of times and then once per refresh. With nothing live and nothing missing, the timer
 *  sleeps until the refresh. */
private class RosterRefreshSchedule(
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
    fun interval(): Long {
        val missed = missed()
        retries.keys.retainAll(missed)
        missed.filterNot(retries::containsKey).forEach { retries[it] = Retry() }
        val untilRefresh = REFRESH_INTERVAL_MS - elapsed
        val beat = if (live.isEmpty()) untilRefresh else LIVE_REFRESH_INTERVAL_MS
        return minOf(untilRefresh, beat, retries.values.minOfOrNull(Retry::left) ?: untilRefresh)
    }

    /** The heads to ask once [waited] has passed. A head that answered during the wait (a credential recheck, a turn's
     *  wait) is not asked again. The refresh asks every head, so it counts as each missing head's retry: one that stays
     *  down settles onto the refresh instead of being asked on its own beat as well. */
    fun next(waited: Long): Map<String, ProviderConfig> {
        elapsed += waited
        retries.keys.retainAll(missed())
        retries.values.forEach { it.pass(waited) }
        val refresh = elapsed >= REFRESH_INTERVAL_MS
        val due = retries.filterValues { refresh || it.due }
        due.values.forEach(Retry::asked)
        if (!refresh) return live + providers.filterKeys(due::containsKey)
        elapsed = 0L
        return providers
    }

    /** The heads whose last ask fell back, read from [missing] as it stands now. */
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

/** What a head's changed credential or model list is told to once its list has been published. */
internal fun interface CredentialChanged {
    suspend fun changed(head: String)
}

/** What runs on the credential recheck's beat once every head's credential has been reread. It says its own failures:
 *  one it throws ends the recheck. */
internal fun interface CredentialBeat {
    suspend fun beat()
}

/** Keeps the endpoint rosters under [statePaths]; live publications from [source] supersede those kept lists. */
internal class ModelRosters(
    statePaths: StatePaths,
    private val log: LogSink,
    private val source: HeadModelsSource,
    private val deadline: Duration = DISCOVERY_DEADLINE,
    private val ticker: Ticker = ProcessTicker(),
    private val credentialTicker: Ticker = ProcessTicker(),
) : HeadDiscoveredModels {

    private val cache = RosterCache(statePaths)
    private val emptyRoster = DiscoveredRoster(emptyList(), emptyList())

    private val byHead = ConcurrentHashMap<String, Observation>()

    private data class Observation(val kept: KeptRoster.Kept, val roster: DiscoveredRoster)

    /** The one-way key of the credential each head's list was last asked with. Written after the list is published,
     *  so a turn that finds its head's credential here reads that credential's list without taking the lock. */
    private val askedWith = ConcurrentHashMap<String, String>()

    /** The provider each head's list is asked of, as [resolve] was handed it, so a turn's wait asks the same one. */
    private val providers = ConcurrentHashMap<String, ProviderConfig>()

    /** One ask per head at a time, so an hourly refresh and a recheck never publish out of order. */
    private val asking = ConcurrentHashMap<String, Mutex>()

    /** Told when a head's credential or the roster it published changes; null until the daemon wires it. */
    @Volatile
    var credentialChanged: CredentialChanged? = null

    /** Told at each beat of the credential recheck, after it; null until the daemon wires it. */
    @Volatile
    var credentialBeat: CredentialBeat? = null

    /** Each head's last fallback line: the hourly refresh says it again only when it changed. A forwarded Claude login
     *  and a local runtime are never asked, so their line printed every hour (the field audit, Oct 13). Its keys are
     *  the heads whose last ask fell back, which the roster timer asks again sooner (RosterRefreshSchedule). */
    private val said = ConcurrentHashMap<String, String>()

    /** Each head's listed ids and `listed at` line, as last said: said again when either changes. The line counts
     *  the rows the endpoint rules out, which are not among those ids, so a row it newly marks unusable is said too. */
    private val listedSaid = ConcurrentHashMap<String, Pair<List<String>, String>>()
    private val boundary = DaemonBoundary()

    /** What [key]'s provider published most recently, or last published when it did not answer. Empty
     *  before [resolve], and for a head whose provider discovered nothing. */
    override fun forHead(key: String): List<DiscoveredModel> = rosterFor(key).models

    override fun rosterFor(key: String): DiscoveredRoster =
        source.authoritativeRosterFor(key) ?: byHead[key]?.roster ?: emptyRoster

    override fun metadataForHead(key: String): List<DiscoveredModel> =
        source.authoritativeRosterFor(key)?.models ?: byHead[key]?.kept?.metadata.orEmpty()

    /** Ask every head's provider at once — [heads] maps a head key to the provider AS THAT HEAD
     *  RESOLVES IT (legacy knobs applied), because that is the endpoint its turns dial — and hold the
     *  answers. With no argument, re-asks every provider already resolved. Never throws for a provider's sake. */
    suspend fun resolve(heads: Map<String, ProviderConfig> = providers.toMap()) {
        coroutineScope { heads.forEach { (key, provider) -> launch { refresh(key, provider, always = true) } } }
    }

    /** Ask again, at once, each head whose credential changed since its list was asked: a sign-in, another account's,
     *  a sign-out, a key set or replaced. A head whose credential is unchanged is not asked here; a list that could not
     *  be fetched is asked again by the roster timer (RosterRefreshSchedule). */
    suspend fun recheck(heads: Map<String, ProviderConfig>) {
        coroutineScope { heads.forEach { (key, provider) -> launch { refresh(key, provider, always = false) } } }
    }

    /** A turn's wait: [key]'s credential is reread as the turn arrives, and a changed one is asked for its list
     *  before the turn goes on, so no turn runs on the list of a credential the head no longer presents. An unchanged
     *  credential costs the turn that reread and never waits on an ask another refresh has in flight. A head
     *  that was never asked has nothing to wait for. */
    override suspend fun awaitCurrent(key: String) {
        val provider = providers[key] ?: return
        if (askedWith[key] != credentialOf(key, provider)) refresh(key, provider, always = false)
    }

    /** Start after the initial [resolve]: the roster timer (RosterRefreshSchedule), and the recheck of every head's
     *  credential, with [credentialBeat] on its beat. Cancelling the daemon scope stops both. */
    fun start(
        scope: CoroutineScope,
        heads: Map<String, ProviderConfig>,
        firstModels: Set<String> = emptySet(),
    ): Job = scope.launch {
        launch {
            while (isActive && credentialTicker.awaitTick(CREDENTIAL_RECHECK_MS)) {
                recheck(heads)
                credentialBeat?.beat()
            }
        }
        val schedule = RosterRefreshSchedule(heads, firstModels, said.keys)
        while (isActive) {
            val wait = schedule.interval()
            if (!ticker.awaitTick(wait)) break
            resolve(schedule.next(wait))
        }
    }

    /** The credential is read before the ask, which reads it again: one that changes in between is asked twice, never
     *  missed. Its key is recorded only once the list it asked for is published (see [askedWith]). */
    private suspend fun refresh(key: String, provider: ProviderConfig, always: Boolean) {
        providers[key] = provider
        val changed = asking.computeIfAbsent(key) { Mutex() }.withLock {
            val now = credentialOf(key, provider)
            val before = askedWith[key]
            val previous = byHead[key]
            if (always || before != now) {
                val observed = modelsFor(key, provider)
                if (previous != observed) byHead[key] = observed
                askedWith[key] = now
            }
            before != null && (before != now || previous != byHead[key])
        }
        // Told after the lock, with the new credential's list published: what it rebuilds reads that list.
        if (changed) credentialChanged?.changed(key)
    }

    /** [key]'s credential now, keyed one way. One that cannot be read is [CREDENTIAL_UNREADABLE]: the ask that follows
     *  reads the same credential, and its line says why. */
    private suspend fun credentialOf(key: String, provider: ProviderConfig): String =
        withTimeoutOrNull(deadline) {
            runInterruptible(ProcessDispatchers().io()) {
                boundary.runCatchingDaemonBoundary { source.presenting(key, provider) ?: NO_CREDENTIAL }
                    .getOrElse { failure ->
                        HandledFailures.record("provider.model_rosters.read_credential", failure, log)
                        CREDENTIAL_UNREADABLE
                    }
            }
        } ?: CREDENTIAL_UNREADABLE

    private suspend fun modelsFor(key: String, provider: ProviderConfig): Observation {
        val answer = withTimeoutOrNull(deadline) {
            runInterruptible(ProcessDispatchers().io()) { ask(key, provider) }
        } ?: Discovery.Unavailable(provider.rosterUrl, "no answer within $deadline")
        return when (answer) {
            is Discovery.Found -> Observation(
                KeptRoster.Kept(answer.models, answer.metadata),
                DiscoveredRoster(answer.models, answer.models),
            ).also { reading ->
                val recovered = said.remove(key) != null
                val previous = byHead[key]
                if (previous?.kept != reading.kept) {
                    Cancellables.runCatchingCancellable { cache.write(key, answer) }.onFailure {
                        log("[$key] models: could not keep the discovered list (${SafeFailureText.render(it)})\n")
                    }
                }
                // A price or window tick changes a row, not what is listed, and is not said.
                val line = "[$key] models: ${listed(answer, provider)}\n"
                val listing = reading.kept.models.map { it.id } to line
                val relisted = listedSaid.put(key, listing) != listing
                if (recovered || relisted) log(line)
            }
            is Discovery.Unavailable -> fallback(key, provider, answer).let {
                Observation(it, DiscoveredRoster(it.models, emptyList()))
            }
        }
    }

    /** What the endpoint listed, and how many of those stay out of the picker and why, so the line
     *  never reads as more models than can join it. A model a declared row covers is in the picker
     *  whatever the filter says, so only the undeclared ones count as kept out. */
    private fun listed(found: Discovery.Found, provider: ProviderConfig): String {
        val keptOut = provider.undeclared(found.models).count { !provider.discovery.admits(it.id) }
        val unusable = if (found.ruledOut == 0) "" else ", ${found.ruledOut} it marks unusable for a turn"
        val filtered = if (keptOut == 0) "" else ", $keptOut kept out by its discovery filter"
        return "${found.models.size + found.ruledOut} listed at ${found.url}$unusable$filtered"
    }

    /** A failure reading the credential or the answer is this head's no-answer, never the daemon's
     *  failed start. Rendered safe: a credential file's parse error can quote the file. */
    private fun ask(key: String, provider: ProviderConfig): Discovery =
        boundary.runCatchingDaemonBoundary { source.discover(key, provider) }
            .getOrElse { Discovery.Unavailable(null, "could not ask (${SafeFailureText.render(it)})") }

    /** The list [provider] published last, or nothing — said once, either way, with where it was asked
     *  when the reason does not already say, and why no kept list stood in when none did. */
    private fun fallback(key: String, provider: ProviderConfig, missed: Discovery.Unavailable): KeptRoster.Kept {
        val at = missed.url?.takeUnless { it in missed.reason }?.let { " (asked at $it)" }.orEmpty()
        val held = byHead[key]?.kept?.takeIf { it.models.isNotEmpty() || it.metadata.isNotEmpty() }
        val kept = held ?: cache.read(key, provider)
        // A list read back from disk says when it was last written, in daemon.log's own clock and shape, so a start
        // that runs on an old one shows it.
        val written = if (held == null) cache.writtenAt(key) else null
        val since = written?.let { LocalDateTime.ofInstant(it, ZoneId.systemDefault()) }
        val line = "[$key] models: ${missed.reason}$at; ${instead(kept, since)}\n"
        if (said.put(key, line) != line) log(line)
        return (kept as? KeptRoster.Kept) ?: KeptRoster.Kept(emptyList())
    }

    private fun instead(kept: KeptRoster, since: LocalDateTime?): String = when (kept) {
        is KeptRoster.Kept -> when {
            kept.models.isEmpty() -> NONE_KEPT
            since == null -> "using the ${kept.models.size} it published last"
            else -> "using the ${kept.models.size} it published last, kept on disk since ${logStamp.format(since)}"
        }
        KeptRoster.None -> NONE_KEPT
        is KeptRoster.OtherUrl -> "the list kept was published at ${kept.url}, so the picker is splice.toml's rows"
        is KeptRoster.Unreadable -> "${kept.reason}, so the picker is splice.toml's rows"
    }
}
