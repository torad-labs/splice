// NEW: 2026-09-22 — every head's discovered models, asked at daemon start and refreshed every 15 minutes
// (V4-440), so its catalog offers what the provider serves rather than only splice.toml's rows.
// The daemon owns the refresh scope; a failed refresh retains the last live answer, and a head whose endpoint did not
// answer is asked again on the short beat, waiting twice as long after each miss, until it answers or its waits reach
// the refresh interval (RosterRefreshSchedule). A miss that asking again cannot fix (no credential, a refused one, a
// provider not asked by design) waits for the refresh, or for its credential to change.
//
// A NEW SIGN-IN IS ASKED AT ONCE (fix 3, 2026-10-27). Setup restarts the daemon before it signs in, so the list
// asked at the start had no credential, and code mode, which that list marks, waited up to an hour. Sign-in never
// calls the daemon (it runs before the daemon is up as often as after), so each head's list records a one-way key
// of the credential it was asked with: a sign-in's token, or an api-key head's key. The credential is reread on a
// short beat, and a changed one is asked at once. A turn on a head whose list was asked with no credential rereads it
// as the turn arrives, so the turn sent the moment after a sign-in, or after a key is set in the console, already runs
// on that credential's list.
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
import splice.app.logStamp
import splice.auth.HeadModelsSource
import splice.core.model.DiscoveredModel
import splice.core.model.DiscoveredRoster
import splice.core.model.HeadDiscoveredModels
import splice.core.topology.ProviderConfig
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.models.discovery.Discovery
import splice.models.discovery.KeptRoster
import splice.models.discovery.RosterCache
import splice.models.list.AskRound
import splice.models.list.RosterMiss
import splice.models.pool.EndpointMisses
import splice.models.pool.RosterRefreshSchedule
import splice.storage.config.StatePaths
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessElapsedNow
import splice.upstream.codemode.ProcessTicker
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// why: the whole wait a vendor can add to a daemon start. ModelsHttp bounds a RESPONSE at 10s but sets
// no connect timeout, so a black-holed SYN would otherwise hold the start for the kernel's TCP retry
// budget (about two minutes); 10s matches the response bound, and every head is asked at once, so ten
// providers cost one wait, not ten.
private val DISCOVERY_DEADLINE: Duration = 10.seconds

// why: long enough that a client retrying a model nobody serves is not a request to every joined gateway each time, and
// short enough that a model the gateway just added runs on a second try.
private val JOINED_ASK_GAP: Duration = 10.seconds
private const val NONE_KEPT = "no list was kept, so the picker is splice.toml's rows"

// why: a sign-in or a key lands as a file the daemon is never told about, so each head's credential is reread on this
// beat. A reread is one small file read per head, or a few per added Claude account for a head that forwards the
// caller's own login (AddedLoginHeaders.watched), and two seconds is less than a person takes from a sign-in to a
// first prompt. A turn on a head that held no credential does not wait for the beat: it rereads the credential as it
// arrives (awaitCurrent).
private const val CREDENTIAL_RECHECK_MS = 2_000L

/** What a head's list was asked with when it presented no credential, and when its credential could not be read.
 *  Neither is a credential key, which is hex. */
private const val NO_CREDENTIAL = "none"
private const val CREDENTIAL_UNREADABLE = "unreadable"

/** A list asked with either of these was asked with no credential the head could use: the next turn waits for a
 *  sign-in's list (awaitCurrent). */
private val NO_USABLE_CREDENTIAL = setOf(NO_CREDENTIAL, CREDENTIAL_UNREADABLE)

/** What a head's changed credential or model list is told to once its list has been published. */
internal fun interface CredentialChanged {
    suspend fun changed(head: String)
}

/** What runs on the credential recheck's beat once every head's credential has been reread. A failure it throws
 *  is recorded, and the recheck goes on. */
internal fun interface CredentialBeat {
    suspend fun beat()
}

/** Keeps the endpoint rosters under [statePaths]; live publications from [source] supersede those kept lists. */
internal class ModelRosters(
    statePaths: StatePaths,
    private val log: LogSink,
    private val source: HeadModelsSource,
    private val deadline: Duration = DISCOVERY_DEADLINE,
    ticker: Ticker = ProcessTicker(),
    private val credentialTicker: Ticker = ProcessTicker(),
    clock: ElapsedClock = ProcessElapsedNow(),
    private val credentialChanged: CredentialChanged? = null,
) : HeadDiscoveredModels {

    private val cache = RosterCache(statePaths)
    private val misses = EndpointMisses(ticker, clock)
    private val emptyRoster = DiscoveredRoster(emptyList(), emptyList())

    private val byHead = ConcurrentHashMap<String, Observation>()

    private data class Observation(val kept: KeptRoster.Kept, val roster: DiscoveredRoster)

    /** The one-way key of the credential each head's list was last asked with. Written after the list is published,
     *  so a turn that finds its head's credential here reads that credential's list without taking the lock. */
    private val askedWith = ConcurrentHashMap<String, String>()

    /** The provider each head's list is asked of, as [resolve] was handed it, so a turn's wait asks the same one. */
    private val providers = ConcurrentHashMap<String, ProviderConfig>()

    /** When a miss last had the joined gateways asked. */
    private val joinedAsked = AtomicReference<TimeMark?>(null)

    /** One ask per head at a time, so a refresh and a recheck never publish out of order. */
    private val asking = ConcurrentHashMap<String, Mutex>()

    /** Each head's last fallback line: a later ask says it again only when it changed. A head that answers the
     *  same way every time (a local runtime with discovery off, a signed-out head) printed its line at every refresh
     *  (the field audit, Oct 13). */
    private val said = ConcurrentHashMap<String, String>()

    /** Each head's listed ids and `listed at` line, as last said: said again when either changes. The line counts
     *  the rows the endpoint rules out, which are not among those ids, so a row it newly marks unusable is said too. */
    private val listedSaid = ConcurrentHashMap<String, Pair<List<String>, String>>()
    private val boundary = DaemonBoundary()
    private val keptStore = KeptRosterStore(cache, source, boundary, log)

    /** What [key]'s provider published most recently, or last published when it did not answer. Empty
     *  before [resolve], and for a head whose provider discovered nothing. */
    override fun forHead(key: String): List<DiscoveredModel> = rosterFor(key).models

    override fun rosterFor(key: String): DiscoveredRoster =
        source.authoritativeRosterFor(key) ?: byHead[key]?.roster ?: emptyRoster

    override fun metadataForHead(key: String): List<DiscoveredModel> =
        source.authoritativeRosterFor(key)?.models ?: byHead[key]?.kept?.metadata.orEmpty()

    /** Ask every head's provider at once — [heads] maps a head key to the provider AS THAT HEAD
     *  RESOLVES IT (legacy knobs applied), because that is the endpoint its turns dial — and hold the
     *  answers. With no argument, re-asks every provider already resolved. Never throws for a provider's sake.
     *  Keys that send one endpoint the same request are answered by one exchange (AskRound), each reading it as its
     *  own: a head and the gateway provider it serves under another key ask one endpoint with one credential. */
    suspend fun resolve(heads: Map<String, ProviderConfig> = providers.toMap()) {
        val round = AskRound()
        coroutineScope { heads.forEach { (key, provider) -> launch { refresh(key, provider, always = true, round) } } }
    }

    /** Ask each joined gateway again, for a turn that names a model none of the lists holds. False when one was asked so
     *  within [JOINED_ASK_GAP]: a client that keeps naming a model nobody serves costs the gateways one ask a gap. */
    suspend fun resolveJoined(): Boolean {
        val joined = providers.filterValues { it.joined }
        val last = joinedAsked.get()
        val now: TimeMark = TimeSource.Monotonic.markNow()
        val due = joined.isNotEmpty() && (last == null || last.elapsedNow() >= JOINED_ASK_GAP)
        if (!due || !joinedAsked.compareAndSet(last, now)) return false
        resolve(joined)
        return true
    }

    /** Ask again, at once, each head whose credential changed since its list was asked: a sign-in, another account's,
     *  a sign-out, a key set or replaced. A head whose credential is unchanged is not asked here; a list whose endpoint
     *  did not answer is asked again by the roster timer (RosterRefreshSchedule). */
    suspend fun recheck(heads: Map<String, ProviderConfig>) {
        val round = AskRound()
        coroutineScope { heads.forEach { (key, provider) -> launch { refresh(key, provider, always = false, round) } } }
    }

    /** A turn's wait, for the turn after a sign-in. A head whose list was asked with no credential it could use rereads
     *  its credential as the turn arrives, and one it holds now is asked for its list before the turn goes on, so the
     *  turn sent the moment after a sign-in runs on that sign-in's list. Any other change (another account, a renewed
     *  token, a replaced key, a sign-out) is left to the credential recheck, which asks within two seconds in the
     *  background: an OAuth head's credential key is a hash of its token, so waiting on every change made the first
     *  turn after each token renewal wait for a list ask and a republish, for a list that does not change. What that
     *  trades: a turn in the first two seconds after an account switch can run on the previous account's list. A head
     *  that held a credential costs the turn nothing here, and a head that was never asked has nothing to wait for. */
    override suspend fun awaitCurrent(key: String) {
        val provider = providers[key] ?: return
        val before = askedWith[key]
        if (before != null && before !in NO_USABLE_CREDENTIAL) return
        if (before != credentialOf(key, provider)) refresh(key, provider, always = false, AskRound())
    }

    /** Start after the initial [resolve]: the kept lists no provider is asked with now are deleted, then the roster
     *  timer (RosterRefreshSchedule), and the recheck of every head's credential, with [credentialBeat] on its beat,
     *  run. Cancelling the daemon scope stops both. */
    fun start(
        scope: CoroutineScope,
        heads: Map<String, ProviderConfig>,
        firstModels: Set<String> = emptySet(),
        credentialBeat: CredentialBeat? = null,
    ): Job = scope.launch {
        launch {
            Cancellables.runCatchingBestEffort {
                runInterruptible(ProcessDispatchers().io()) { keptStore.retain(heads) }
            }.onFailure { HandledFailures.record("provider.model_rosters.retain_kept", it, log) }
        }
        launch {
            while (isActive && credentialTicker.awaitTick(CREDENTIAL_RECHECK_MS)) {
                Cancellables.runCatchingBestEffort {
                    recheck(heads)
                    credentialBeat?.beat()
                }.onFailure { HandledFailures.record("provider.model_rosters.credential_recheck", it) }
            }
        }
        val schedule = RosterRefreshSchedule(heads, firstModels, misses.heads)
        while (isActive) {
            val seen = misses.seen()
            val wait = schedule.interval()
            val slept = misses.sleep(wait, seen) ?: break
            if (slept < wait) schedule.passed(slept) else resolve(schedule.next(wait))
        }
    }

    /** The credential is read before the ask, which reads it again: one that changes in between is asked twice, never
     *  missed. Its key is recorded only once the list it asked for is published (see [askedWith]). */
    private suspend fun refresh(key: String, provider: ProviderConfig, always: Boolean, round: AskRound) {
        providers[key] = provider
        val changed = asking.computeIfAbsent(key) { Mutex() }.withLock {
            val started = TimeSource.Monotonic.markNow()
            val now = credentialOf(key, provider)
            val before = askedWith[key]
            val previous = byHead[key]
            if (always || before != now) {
                val observed = modelsFor(key, provider, round, deadline - started.elapsedNow())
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

    /** Asked within [left], what the credential's own read left of the [deadline]. */
    private suspend fun modelsFor(
        key: String,
        provider: ProviderConfig,
        round: AskRound,
        left: Duration,
    ): Observation {
        val answer = withTimeoutOrNull(left) {
            runInterruptible(ProcessDispatchers().io()) { ask(key, provider, round) }
        } ?: Discovery.Unavailable(provider.rosterUrl, "no answer within $deadline", RosterMiss.ENDPOINT)
        return when (answer) {
            is Discovery.Found -> {
                val canonical = keptStore.keep(key, answer)
                Observation(canonical, DiscoveredRoster(canonical.models, canonical.models)).also { reading ->
                    misses.answered(key)
                    val recovered = said.remove(key) != null
                    // A price or window tick changes a row, not what is listed, and is not said.
                    val line = "[$key] models: ${listed(answer, provider)}\n"
                    val listing = reading.kept.models.map { it.id } to line
                    val relisted = listedSaid.put(key, listing) != listing
                    if (recovered || relisted) log(line)
                }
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
     *  failed start. Rendered safe: a credential file's parse error can quote the file. Nothing was asked, and a
     *  credential that could not be read is asked again once it can be (the credential recheck). */
    private fun ask(key: String, provider: ProviderConfig, round: AskRound): Discovery =
        boundary.runCatchingDaemonBoundary { source.discover(key, provider, round) }
            .getOrElse { failure ->
                Discovery.Unavailable(null, "could not ask (${SafeFailureText.render(failure)})", RosterMiss.NOT_ASKED)
            }

    /** The list [provider] published last, or nothing — said once, either way, with where it was asked
     *  when the reason does not already say, and why no kept list stood in when none did. */
    private fun fallback(key: String, provider: ProviderConfig, missed: Discovery.Unavailable): KeptRoster.Kept {
        misses.missed(key, missed.miss)
        val at = missed.url?.takeUnless { it in missed.reason }?.let { " (asked at $it)" }.orEmpty()
        val held = byHead[key]?.kept?.takeIf { it.models.isNotEmpty() || it.metadata.isNotEmpty() }
        // A list read back from disk says when it was last written, in daemon.log's own clock and shape, so a start
        // that runs on an old one shows it.
        val (kept, writtenAt) = if (held != null) held to null else keptStore.read(key, provider)
        val since = writtenAt?.let { LocalDateTime.ofInstant(it, ZoneId.systemDefault()) }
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

/** One kept model list per endpoint and account: coordinates disk writes and reads under request cache keys so keys
 *  asking one endpoint as one account share one kept file on disk and one kept snapshot in memory. */
private class KeptRosterStore(
    private val cache: RosterCache,
    private val source: HeadModelsSource,
    private val boundary: DaemonBoundary,
    private val log: LogSink,
) {
    private val written = ConcurrentHashMap<String, KeptRoster.Kept>()
    private val writing = ConcurrentHashMap<String, Mutex>()

    suspend fun keep(key: String, found: Discovery.Found): KeptRoster.Kept {
        val cacheKey = found.cacheKey ?: key
        val kept = KeptRoster.Kept(found.models, found.metadata)
        return writing.computeIfAbsent(cacheKey) { Mutex() }.withLock {
            val prior = written[cacheKey]
            if (prior == kept) {
                prior
            } else {
                Cancellables.runCatchingCancellable {
                    cache.write(cacheKey, found)
                    written[cacheKey] = kept
                }.onFailure {
                    log("[$key] models: could not keep the discovered list (${SafeFailureText.render(it)})\n")
                }
                kept
            }
        }
    }

    /** Delete the kept lists no configured provider is asked with now. */
    fun retain(heads: Map<String, ProviderConfig>) {
        cache.retain(heads.flatMap { (key, provider) -> source.cacheKeys(key, provider) }.toSet())
    }

    fun read(key: String, provider: ProviderConfig): Pair<KeptRoster, Instant?> {
        val keys = boundary.runCatchingDaemonBoundary { source.cacheKeys(key, provider) }
            .getOrElse { failure ->
                HandledFailures.record("provider.model_rosters.cache_keys", failure, log)
                emptyList()
            }
        var problem: KeptRoster? = null
        for (cacheKey in keys) {
            when (val found = cache.read(cacheKey, provider)) {
                is KeptRoster.Kept -> return found to cache.writtenAt(cacheKey)
                KeptRoster.None -> Unit
                is KeptRoster.OtherUrl, is KeptRoster.Unreadable -> if (problem == null) problem = found
            }
        }
        val legacy = cache.read(key, provider)
        return when {
            legacy !is KeptRoster.None -> legacy to cache.writtenAt(key)
            problem != null -> problem to null
            else -> KeptRoster.None to null
        }
    }
}
