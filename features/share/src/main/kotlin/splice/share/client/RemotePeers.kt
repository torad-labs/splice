// NEW: sessions on the owner's machines, as if local (docs/specs/door-network.md, "7. Peers on the tailnet", decision of
// Dec 21, 2026; docs/peers.md, "Sessions on your other machines"). The directory of the sessions this machine's owner
// runs on their other machines: each machine Tailscale lists (TailnetMachines) asked for its `GET /peers` on the share
// port, all at once and briefly, kept a few seconds and asked again when a lookup finds nothing. A machine that refuses
// or does not answer adds nothing and says nothing. A sender a message just came from is listed at once, so a reply by
// its plain name goes back before the next poll. The names: a remote session is listed under its own plain name, and as
// `<name>@<machine>` only when a session here or on another machine has the same name.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 8, addendum of
// Dec 21, 2026): a machine also lists its plain Claude Code sessions (Claude Desktop's among them), which are no peer
// or seat: each under its session name, which is free text a person typed, with its session id. A message to one names
// that id on the wire, since a name need not be unique there; a person and Claude Code read the name. Two of them with
// one name on one machine are each listed under the short form of their session id at that machine.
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
    /** A plain Claude Code session's id, for a session its machine lists from its registry (`source: "session"`)
     *  rather than as a peer or a seat; null for those. */
    val sessionId: String? = null,
) {
    /** The explicit address, `<name>@<machine>`, which reaches this session when no other there has its name. */
    public val address: String get() = "$name@$machine"

    /** What a message to this session names as its `to`, which the other machine's resolver reads: a plain
     *  session's id, else the name. */
    public val target: String get() = sessionId ?: name

    /** What tells this session from every other one listed: a plain session's id at its machine, else [address]. */
    public val key: String get() = sessionId?.let { "$SESSION_SOURCE:$it@$machine" } ?: address

    /** An address that names this one session among [listed], even beside another of its name on its machine: the
     *  short form of a plain session's id at its machine, longer where another id there starts the same, else
     *  [address]. */
    public fun idAddress(listed: List<RemotePeer>): String {
        val id = sessionId ?: return address
        val others = listed.filter { it.machine == machine }.mapNotNull { it.sessionId } - id
        val length = (SESSION_SHORT_ID_CHARS..id.length).firstOrNull { n -> others.none { it.startsWith(id.take(n)) } }
        return "${id.take(length ?: id.length)}@$machine"
    }

    /** Whether [query] names this session as a local target would: its name, its seat or its display name, and for
     *  a plain session its id or a prefix of it at least 8 characters long. */
    public fun answers(query: String): Boolean = query == name || query == seat || query == displayName ||
        (sessionId != null && query.length >= SESSION_SHORT_ID_CHARS && sessionId.startsWith(query))
}

/** The names and ids a plain Claude Code session is listed and addressed by across machines. A name is free text a
 *  person typed, so only one an envelope attribute carries as written, with no control character, is shown. */
public class SessionNames {
    private val names = Regex(SESSION_NAME_PATTERN)
    private val ids = Regex(SESSION_ID_PATTERN)

    /** Whether [value] may be shown as a session's name: one an envelope attribute carries as written, with no other
     *  control or format character, no `@`, no space at either end, and 128 characters at most. */
    public fun safe(value: String): Boolean = names.matches(value)

    /** Whether [value] is a well-formed session id: 8 to 128 of letters, digits, `-` and `_`. */
    public fun id(value: String): Boolean = ids.matches(value)

    /** The name a session with [sessionId] is shown by: [name] when it may be shown, else its short id. */
    public fun shown(name: String?, sessionId: String): String =
        name?.takeIf(::safe) ?: sessionId.take(SESSION_SHORT_ID_CHARS)
}

/** A remote session and the name this machine lists it under: its plain name, or its address on a collision. */
public data class ListedPeer(val peer: RemotePeer, val label: String)

/** What one machine lists on `GET /peers`; null when it refuses, cannot be reached, or answers something else. */
public fun interface RemotePeerReads {
    public suspend fun peers(machine: TailnetMachine): List<RemotePeer>?
}

/** The names remote sessions are listed under, beside the names [local] sessions here answer to. */
public class RemotePeerLabels(private val local: Set<String>) {
    /** Each of [peers] under its plain name, unless a session here or another remote one has that name too; then
     *  under its address, or, beside another of its name on its own machine, under its [RemotePeer.idAddress]. */
    public fun of(peers: List<RemotePeer>): List<ListedPeer> {
        val unique = peers.distinctBy { it.key }
        val counts = unique.groupingBy { it.name }.eachCount()
        val addresses = unique.groupingBy { it.address }.eachCount()
        return unique.map { peer ->
            val label = when {
                (addresses[peer.address] ?: 0) > 1 -> peer.idAddress(unique)
                peer.name in local || (counts[peer.name] ?: 0) > 1 -> peer.address
                else -> peer.name
            }
            ListedPeer(peer, label)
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

    /** A message just came from [peer] (a named peer, or a plain session by its name and id): it is listed at once,
     *  for [HEARD_KEPT_MS], so a reply to it by its plain name finds it before the next poll does. */
    public fun heard(peer: RemotePeer) {
        synchronized(lock) {
            heard.remove(peer.key)
            heard[peer.key] = Heard(clock(), peer)
            if (heard.size > HEARD_KEPT) heard.remove(heard.keys.first())
        }
    }

    /** [listed], then each sender heard from lately that [listed] does not hold. */
    private fun withHeard(listed: List<RemotePeer>): List<RemotePeer> {
        val now = clock()
        val keys = listed.mapTo(HashSet()) { it.key }
        val recent = synchronized(lock) {
            heard.values.removeIf { now - it.at >= HEARD_KEPT_MS }
            heard.values.map { it.peer }
        }
        return listed + recent.filterNot { it.key in keys }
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

/** The `source` a machine's `GET /peers` marks a plain Claude Code session's row with, beside its peers' and seats'. */
public const val SESSION_SOURCE: String = "session"

// why: the leading characters of a session id that stand for it: the shortest prefix a resolver takes as naming one.
private const val SESSION_SHORT_ID_CHARS = 8

// why: a session's name is free text a person typed. One an envelope attribute carries as written (no quote, angle
// bracket or line break; PeerWire.attributeSafe), with no other control or format character, no `@` (an address splits
// there), no space at either end, and 128 characters at most, may be shown on another machine; any other is not.
private const val SESSION_NAME_PATTERN =
    "^(?=\\S)[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\"<>@]{1,128}(?<=\\S)$"

// why: a Claude Code session id as its registry writes one (a UUID): letters, digits, `-` and `_`, from the 8 a prefix
// needs to 128.
private const val SESSION_ID_PATTERN = "^[A-Za-z0-9][A-Za-z0-9_-]{7,127}$"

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
