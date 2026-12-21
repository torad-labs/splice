// NEW: sessions on the owner's machines, as if local (docs/specs/door-network.md, "7. Peers on the tailnet", decision of
// Dec 21, 2026; docs/peers.md, "Sessions on your other machines"). The directory of the sessions this machine's owner
// runs on their other machines: each machine Tailscale lists (TailnetMachines) asked for its `GET /peers` on the share
// port, all at once and briefly, kept a few seconds and asked again when a lookup finds nothing. A machine that refuses
// or does not answer adds nothing and says nothing. A sender a message just came from is listed at once, so a reply by
// its plain name goes back before the next poll. The names: a remote session is listed under its own plain name, and as
// `<name>@<machine>` only when a session here or on another machine has the same name.
package splice.share.client

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock

/** One session on another machine of this machine's owner, as that machine lists it, and the [machine] it runs on. */
public data class RemotePeer(
    val name: String,
    val machine: String,
    val displayName: String? = null,
    val seat: String? = null,
    val alive: Boolean = true,
    val transport: String? = null,
) {
    /** The explicit address, `<name>@<machine>`, which always reaches this one session. */
    public val address: String get() = "$name@$machine"

    /** Whether [query] names this session as a local target would: its name, its seat or its display name. */
    public fun answers(query: String): Boolean = query == name || query == seat || query == displayName
}

/** A remote session and the name this machine lists it under: its plain name, or its address on a collision. */
public data class ListedPeer(val peer: RemotePeer, val label: String)

/** What one machine lists on `GET /peers`; null when it refuses, cannot be reached, or answers something else. */
public fun interface RemotePeerReads {
    public suspend fun peers(machine: TailnetMachine): List<RemotePeer>?
}

/** The names remote sessions are listed under, beside the names [local] sessions here answer to. */
public class RemotePeerLabels(private val local: Set<String>) {
    /** Each of [peers] under its plain name, unless a session here or another remote one has that name too. */
    public fun of(peers: List<RemotePeer>): List<ListedPeer> {
        val unique = peers.distinctBy { it.address }
        val counts = unique.groupingBy { it.name }.eachCount()
        return unique.map { peer ->
            val shared = peer.name in local || (counts[peer.name] ?: 0) > 1
            ListedPeer(peer, if (shared) peer.address else peer.name)
        }
    }
}

/** The sessions on this machine's owner's other machines, asked of [machines] through [reads]. */
public class RemotePeerDirectory(
    private val machines: TailnetMachines,
    private val reads: RemotePeerReads,
    private val io: CoroutineDispatcher,
    private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    private val refreshing = Mutex()
    private val lock = Any()
    private val heard = LinkedHashMap<String, Heard>()

    @Volatile
    private var polled: Polled? = null

    private data class Polled(val at: Long, val peers: List<RemotePeer>)

    private data class Heard(val at: Long, val peer: RemotePeer)

    /** Every session the other machines list, asked again once the last answers are [DIRECTORY_REFRESH_MS] old, with the
     *  senders heard from lately that their machine did not list. */
    public suspend fun peers(): List<RemotePeer> {
        val kept = polled
        val listed = if (kept != null && clock() - kept.at < DIRECTORY_REFRESH_MS) kept.peers else refresh(kept?.at)
        return withHeard(listed)
    }

    /** The remote sessions [query] names. A miss asks the machines again, at most once in [MISS_REFRESH_MS], since a
     *  session may have started there since the last poll. */
    public suspend fun lookup(query: String): List<RemotePeer> {
        val found = peers().filter { it.answers(query) }
        val at = polled?.at
        if (found.isNotEmpty() || asked(at)) return found
        return withHeard(refresh(at)).filter { it.answers(query) }
    }

    /** Whether the machines were asked within [MISS_REFRESH_MS] of now, by the poll at [at]. */
    private fun asked(at: Long?): Boolean = at != null && clock() - at < MISS_REFRESH_MS

    /** A message just came from [name] on [machine]: it is listed at once, for [HEARD_KEPT_MS], so a reply to it by its
     *  plain name finds it before the next poll does. */
    public fun heard(machine: String, name: String) {
        val peer = RemotePeer(name, machine)
        synchronized(lock) {
            heard.remove(peer.address)
            heard[peer.address] = Heard(clock(), peer)
            if (heard.size > HEARD_KEPT) heard.remove(heard.keys.first())
        }
    }

    /** [listed], then each sender heard from lately that [listed] does not hold. */
    private fun withHeard(listed: List<RemotePeer>): List<RemotePeer> {
        val now = clock()
        val addresses = listed.mapTo(HashSet()) { it.address }
        val recent = synchronized(lock) {
            heard.values.removeIf { now - it.at >= HEARD_KEPT_MS }
            heard.values.map { it.peer }
        }
        return listed + recent.filterNot { it.address in addresses }
    }

    /** Asks every machine at once, each for at most [REMOTE_POLL_MS]; another caller's answer since [seen] is taken instead. */
    private suspend fun refresh(seen: Long?): List<RemotePeer> = refreshing.withLock {
        val kept = polled
        if (kept != null && kept.at != seen) return@withLock kept.peers
        val at = clock()
        val owned = withContext(io) { machines.owned() }
        val peers = coroutineScope {
            owned.map { machine -> async { withTimeoutOrNull(REMOTE_POLL_MS) { reads.peers(machine) }.orEmpty() } }
                .awaitAll()
        }.flatten()
        polled = Polled(at, peers)
        peers
    }
}

/** How long one machine is given to list its sessions: a tailnet peer answers from memory in milliseconds. */
public const val REMOTE_POLL_MS: Long = 1_500L

// why: sessions start and end in minutes; ten seconds keeps a list current without asking every machine per call.
private const val DIRECTORY_REFRESH_MS = 10_000L

// why: a send to a name nobody listed asks again, but a burst of such sends asks once, not once each.
private const val MISS_REFRESH_MS = 2_000L

// why: a reply usually comes within minutes; past that, the sender's own machine lists it, or it has gone.
private const val HEARD_KEPT_MS = 600_000L

// why: the senders one person's machines message from in ten minutes; an older one is dropped first.
private const val HEARD_KEPT = 128
