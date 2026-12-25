// NEW: server mode (docs/specs/server-mode.md, F4). One provider's servers as a turn sees them. A provider that lists
// `[[providers.<p>.upstreams]]` is several machines behind one API, and this is the one place that knows which of them
// can take a turn now and how many each is answering:
//
//   - a turn takes a lease on the healthy server with the least in flight, the first listed among equals, or on the
//     one its person prefers while that one is healthy, and gives the lease back when it ends;
//   - a Claude Code session's turn goes back to the server that served its last one while that one is healthy (F11),
//     however busy, since its prompt is cached there; a session whose server went down moves once, and its new
//     server is its home from then, the old one back or not;
//   - with server mode's `inflight_per_upstream` (#791), a server that holds that many takes no more while another
//     healthy one has room: a session's server that is full gives the turn to the least busy healthy one with room,
//     and stays the session's home for its next turn, and a person's preferred one that is full gives a new session's
//     turn to the least busy with room. Server mode reserves a place for each turn it admits ([UpstreamPool.reserve]),
//     counted against the servers' room together with every lease, so the turns it admitted before any of them leased
//     never add up past the cap; the turn's first lease takes the place, and its end gives back one never taken;
//   - a health check that fails takes a server out, and so does a connection it refuses, at once and before the next
//     check; only a health check that passes brings it back;
//   - only a legacy health-checked pool without a cap still gives a lease when none is healthy, so whoever sends a
//     turn anyway hears the server's own answer. Completion-checked pools never give a lease on a down server.
//
// A server starts healthy, so a daemon that just booted serves before its first check lands; the first check and the
// first refused connection correct that within moments. Where a completion probe holds each server out until one passes
// (`[server.probe] at_start`), a server starts down instead, and its first failed check says why in the log. The pool
// holds no network: what checks health tells it ([UpstreamPool.checked]), and what sends a turn tells it
// ([UpstreamLease.refused]).
package splice.core.pool

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import splice.core.failure.Decline
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink

/** One server of a pool as it reads now: what the operator's list of upstreams shows. */
public data class UpstreamReading(
    val provider: String,
    val name: String,
    val url: String,
    val healthy: Boolean,
    val inflight: Int,
)

/** What changed when [UpstreamPool.updateServers] applied a new server list at runtime. */
public data class UpstreamDiff(
    val added: List<UpstreamConfig>,
    val removed: List<UpstreamConfig>,
    val changed: Boolean,
)

/** One server's state, read and changed only under its pool's lock. */
internal class UpstreamMember(val config: UpstreamConfig, var healthy: Boolean) {
    /** Held out from the start and not yet passed a check, so it has never taken a turn. */
    var held: Boolean = !healthy

    /** Whether a check of it has come back yet. */
    var asked: Boolean = false
    var inflight: Int = 0
    private val readiness = MutableStateFlow<UpstreamReadyEpoch?>(null)
    val identity = UpstreamIdentity(config, readiness.asStateFlow())

    fun probeState(): UpstreamProbeState = UpstreamProbeState(identity, healthy, asked, readiness.value)

    fun hold(pool: UpstreamPool): UpstreamLease = UpstreamLease(pool, this).also { inflight++ }

    fun retire() {
        readiness.value = null
    }

    fun reading(provider: String): UpstreamReading =
        UpstreamReading(provider, config.name, config.url, healthy, inflight)

    fun markDown(provider: String, why: String, othersUp: Boolean, log: LogSink, loud: Boolean = healthy) {
        if (loud) {
            val others = if (othersUp) "the others take its turns" else "none is up"
            log("[$provider] upstream ${config.name} $why; $others until it passes a health check\n")
        }
        healthy = false
        readiness.value = null
    }

    fun markChecked(provider: String, ready: Boolean, said: String, othersUp: Boolean, log: LogSink) {
        val first = !asked
        asked = true
        if (ready) {
            val again = if (held) "" else " again"
            if (!healthy) log("[$provider] upstream ${config.name} passed its health check; it takes turns$again\n")
            healthy = true
            held = false
            if (readiness.value == null) readiness.value = UpstreamReadyEpoch()
        } else {
            // A server held out from the start says why at its first check, as one taken out does when it goes down.
            markDown(provider, "failed its health check ($said)", othersUp, log, loud = healthy || held && first)
        }
    }
}

public class UpstreamPool(
    /** The provider these servers are, by its key in splice.toml. */
    public val provider: String,
    upstreams: List<UpstreamConfig>,
    private val log: LogSink,
    /** The most turns each server takes at once, server mode's `inflight_per_upstream` (#791), held from the pool's
     *  first lease; 0 takes any number. */
    cap: Int = 0,
    /** Whether a server takes turns before its first check answers: true, as server mode always did, unless a
     *  completion probe holds each one out until it passes. */
    private val startHealthy: Boolean = true,
    /** Whether an uncapped pool may still try down servers when none is up, for legacy health checks only. */
    private val allowUnhealthyFallback: Boolean = startHealthy,
    /** The seconds between two checks of a server, server mode's `Retry-After` on a turn refused because none is up
     *  (#791): about when each server will have been asked again. One can come back sooner, at start-up or at a check
     *  already under way; a client that tries sooner is only refused again. */
    public val recheckSeconds: Long = 1,
) {
    private var members: List<UpstreamMember> = upstreams.map { UpstreamMember(it, startHealthy) }
    private val choices = UpstreamChoices(this)

    // The most turns each server takes at once (server mode's `inflight_per_upstream`); 0 takes any number.
    private var each = cap

    // The turns server mode admitted that have not leased yet, by the id it named each by: each holds a place.
    private val reservations = HashSet<String>()

    /** The servers as the pool currently lists them: their names, and where each is asked for its health. */
    public val upstreams: List<UpstreamConfig>
        @Synchronized get() = members.map { it.config }

    /** Whether any server can take a turn. */
    public val up: Boolean
        @Synchronized get() = members.any { it.healthy }

    /** Active member generations and their probe state, in directory order. */
    public val probeStates: List<UpstreamProbeState>
        @Synchronized get() = members.map { it.probeState() }

    /** Every server as it reads now, in the pool's current order. */
    @Synchronized
    public fun readings(): List<UpstreamReading> = members.map { it.reading(provider) }

    /** Hot-swaps this pool's active server list without restarting. Entries matching an existing `(name, url,
     *  healthPath)` reuse their exact member instance (keeping health and in-flight count). Entries whose URL or
     *  health path changed under the same name get a new member while in-flight leases keep finishing on the old
     *  member and session stickiness follows the server's name to the new address. */
    @Synchronized
    public fun updateServers(next: List<UpstreamConfig>): UpstreamDiff {
        val previous = members
        val nextConfigs = next.toList()
        if (previous.map { it.config } == nextConfigs) {
            return UpstreamDiff(emptyList(), emptyList(), changed = false)
        }
        val previousByConfig = previous.associateBy { it.config }
        val nextConfigSet = nextConfigs.toSet()
        members = nextConfigs.map { cfg -> previousByConfig[cfg] ?: UpstreamMember(cfg, startHealthy) }
        val added = nextConfigs.filter { it !in previousByConfig }
        val retired = previous.filter { it.config !in nextConfigSet }
        retired.forEach(UpstreamMember::retire)
        val removed = retired.map { it.config }
        return UpstreamDiff(added = added, removed = removed, changed = true)
    }

    /** Each server takes at most [most] turns at once from now; 0 takes any number. */
    @Synchronized
    public fun capEach(most: Int) {
        each = most
    }

    /** A place for the turn server mode names [turn], with each server taking at most [most] turns at once from now
     *  (`inflight_per_upstream`, #791): true when the healthy servers' room, less the places already reserved, has one
     *  left, which is then this turn's until its first lease ([lease]) or [unreserve]. False refuses the turn. With
     *  none healthy the turn is not the cap's to refuse: server mode's own 503 naming the upstreams says so. */
    @Synchronized
    public fun reserve(turn: String, most: Int): Boolean {
        each = most
        val healthy = members.filter { it.healthy }
        if (healthy.isNotEmpty() && room(healthy) <= reservations.size) return false
        reservations += turn
        return true
    }

    /** The turn named [turn] ended: a place it reserved and never leased is free again. */
    @Synchronized
    public fun unreserve(turn: String) {
        reservations -= turn
    }

    /** A place on the server a turn goes to now: the one that served [session]'s last turn while it is healthy, else
     *  [preferred] while a server of that name is healthy, else the healthy one with the least in flight. Only legacy
     *  health checks allow an uncapped pool with no healthy server to try a down one. Under a cap a session whose home
     *  is full goes to the least busy healthy server with room and keeps its home, since its prompt is cached
     *  there. A [turn] server mode reserved a place for takes it here; any other lease takes a place only where one is
     *  left beside the reserved ones. Under a cap no lease is ever given on a server that is full or down: with no place
     *  left, null, and the turn is sent nowhere ([full] says why to its person while one is up). A healthy server
     *  chosen for a [session] with no healthy home is where its next turn goes. The turn counts as in flight there until
     *  the lease is released. */
    @Synchronized
    public fun lease(preferred: String? = null, session: String? = null, turn: String? = null): UpstreamLease? {
        val reserved = turn != null && reservations.remove(turn)
        val healthy = members.filter { it.healthy }
        val open = open(healthy, reserved) ?: return null
        return choices.take(healthy, open, preferred, session)
    }

    /** Takes a slot on a checked eligible member. A translated server turn consumes its existing reservation [turn]
     *  under the same lock as eligibility and capacity; its session home counts only inside the eligible cohort. */
    @Synchronized
    public fun offer(
        allowed: UpstreamCandidates,
        preferred: String?,
        cap: Int? = null,
        session: String? = null,
        turn: String? = null,
    ): UpstreamOffer {
        if (cap != null) each = cap
        val reserved = turn != null && reservations.remove(turn)
        val eligible = members.filter { allowed.allows(it.identity) }
        if (eligible.isEmpty()) return UpstreamOffer.Unavailable
        val totalRoom = room(members.filter { it.healthy })
        val available = open(eligible, reserved, totalRoom) ?: return UpstreamOffer.Full
        return UpstreamOffer.Held(choices.take(eligible, available, preferred, session))
    }

    /** Healthy servers with room, or all servers if the uncapped legacy fallback applies; null if no lease is possible. */
    private fun open(healthy: List<UpstreamMember>, reserved: Boolean, totalRoom: Long? = null): List<UpstreamMember>? {
        if (each <= 0) {
            val available = if (healthy.isEmpty() && allowUnhealthyFallback) members else healthy
            return available.takeIf { it.isNotEmpty() }
        }
        val roomy = healthy.filter { it.inflight < each }
        val spare = reserved || (totalRoom ?: room(healthy)) > reservations.size
        return roomy.takeIf { spare && it.isNotEmpty() }
    }

    /** What a turn [lease] found no place for is told: every server that could take it holds the cap's number. */
    @Synchronized
    public fun full(): Decline.UpstreamsFull = Decline.UpstreamsFull(provider, each)

    /** How many more turns [servers] take under the cap, in Long: a cap near Int.MAX_VALUE times the servers would
     *  wrap negative in Int and leave no room at all. */
    private fun room(servers: List<UpstreamMember>): Long =
        servers.sumOf { (each - it.inflight).coerceAtLeast(0).toLong() }

    /** What a health watcher saw. A result from a retired generation cannot affect its replacement. */
    @Synchronized
    public fun checked(identity: UpstreamIdentity, healthy: Boolean, said: String) {
        val member = members.firstOrNull { it.identity === identity } ?: return
        val othersUp = members.any { it !== member && it.healthy }
        member.markChecked(provider, healthy, said, othersUp, log)
    }

    /** What a health check of the server [name] found; [said] is how it answered, for the log. */
    @Synchronized
    public fun checked(name: String, healthy: Boolean, said: String) {
        val member = members.firstOrNull { it.config.name == name } ?: return
        val othersUp = members.any { it !== member && it.healthy }
        member.markChecked(provider, healthy, said, othersUp, log)
    }

    @Synchronized
    internal fun refused(member: UpstreamMember) {
        if (members.none { it === member }) {
            member.healthy = false
            return
        }
        val othersUp = members.any { it !== member && it.healthy }
        member.markDown(provider, "took no connection", othersUp, log)
    }

    @Synchronized
    internal fun released(member: UpstreamMember) {
        member.inflight--
    }

    @Synchronized
    internal fun healthy(member: UpstreamMember): Boolean = member.healthy
}

/** One turn's place on one server of a pool, given back once however often [release] is called. */
public class UpstreamLease internal constructor(private val pool: UpstreamPool, private val member: UpstreamMember) {
    private var released = false

    public val identity: UpstreamIdentity get() = member.identity
    public val readyEpoch: UpstreamReadyEpoch? = member.identity.readyEpoch.value
    public val name: String get() = member.config.name

    /** The server's API root, without a trailing slash. */
    public val url: String get() = member.config.base

    /** Whether the server still reads healthy. */
    public val healthy: Boolean get() = pool.healthy(member)

    /** The server took no connection for this turn's request, so nothing of the request reached it: it reads
     *  unhealthy from now, for every turn, until a health check passes. */
    public fun refused() {
        pool.refused(member)
    }

    @Synchronized
    public fun release() {
        if (!released) pool.released(member)
        released = true
    }
}

/** The same session/preference ordering inside either the ordinary or the model-eligible cohort. */
private class UpstreamChoices(private val pool: UpstreamPool) {
    private val homes = SessionHomes()

    fun take(
        candidates: List<UpstreamMember>,
        open: List<UpstreamMember>,
        preferred: String?,
        session: String?,
    ): UpstreamLease {
        val home = homes.of(session)?.let { name -> candidates.firstOrNull { it.config.name == name } }
        val chosen = choose(open, home, preferred)
        // A session with no eligible home moves; one whose home is only full keeps its home.
        val moves = home == null && chosen.healthy
        if (session != null && moves) homes.served(session, chosen.config.name)
        return chosen.hold(pool)
    }

    private fun choose(open: List<UpstreamMember>, home: UpstreamMember?, preferred: String?): UpstreamMember = when {
        home != null && home in open -> home
        home != null -> open.minBy { it.inflight }
        else -> open.firstOrNull { it.config.name == preferred } ?: open.minBy { it.inflight }
    }
}

/** The header a turn handed to a head names its person's preferred upstream in. The listeners that relay other
 *  machines' turns set it themselves and never pass on one a caller sent. */
public const val PREFERRED_UPSTREAM_HEADER: String = "x-splice-upstream"

/** Whether a live pool has complete model coverage across all its members. */
public enum class PoolModelCoverage { COMPLETE, INCOMPLETE }
