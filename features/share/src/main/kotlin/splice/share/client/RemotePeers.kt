// NEW: sessions on the owner's machines, as if local (docs/specs/door-network.md, "7. Peers on the tailnet", decision of
// Dec 21, 2026; docs/peers.md, "Sessions on your other machines"). One session on another machine and the names it is
// listed under here: its own plain name, and `<name>@<machine>` only when a session here or on another machine has the
// same name.
//
// Jan 2, 2027: the directory that asked each machine Tailscale listed for its `GET /peers` on the share port is
// removed with share mode. What a session on another machine is, and how it is named here, stay for whatever lists
// them next (TailnetPeerSends).
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 8, addendum of
// Dec 21, 2026): a machine also lists its plain Claude Code sessions (Claude Desktop's among them), which are no peer
// or seat: each under its session name, which is free text a person typed, with its session id. A message to one names
// that id on the wire, since a name need not be unique there; a person and Claude Code read the name. Two of them with
// one name on one machine are each listed under the short form of their session id at that machine.
package splice.share.client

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
