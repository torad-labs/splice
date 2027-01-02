// NEW: a peer address read (docs/peers.md, Dec 21, 2026). A peer address is `<peer>@<machine>`; a target with no `@`,
// or whose machine is this one, stays a local send. What another machine answered a message is a TailnetPeerReply.
//
// Jan 2, 2027: share mode carried a message to another machine, at that machine's share listener on a tailnet
// address, and is removed with the Tailscale CLI it asked for this machine's name and the owner's other machines.
// The address and the reply stay, as the seam the send route holds (TailnetPeerSends).
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): before the @ of an address may go a
// plain Claude Code session's name, spaces and all, and a send to such a session names its session id as the `to` the
// other machine reads (PeerDestination.Machine.to).
package splice.share.client

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.share.server.LOCALHOST

/** Where a peer address sends. */
public sealed class PeerDestination {
    /** This machine: [target] is what the local resolution reads (the address without `@<this machine>`). */
    public data class Here(val target: String) : PeerDestination()

    /** Another machine: [peer] is the target there as a person named it, [machine] its name, and
     *  [to] what the message names for that machine's resolver: [peer], or a plain session's id. */
    public data class Machine(val peer: String, val machine: String, val to: String = peer) : PeerDestination() {
        /** The address as the sender wrote it, which a sendTo scope names. */
        public val address: String get() = "$peer@$machine"
    }

    /** Nowhere: [reason] says what a peer address looks like. */
    public data class Malformed(val reason: String) : PeerDestination()
}

/** Reads a peer address against this machine's own name, its OS host name ([localName]). */
public class PeerDestinations(private val localName: String) {
    private val machineName = Regex(MACHINE_NAME_PATTERN)
    private val peerName = Regex(PEER_PART_PATTERN)
    private val sessions = SessionNames()

    /** Where [to] sends. */
    public fun route(to: String): PeerDestination {
        if ('@' !in to) return PeerDestination.Here(to)
        val peer = to.substringBefore('@')
        val machine = to.substringAfter('@').lowercase()
        return when {
            to.count { it == '@' } > 1 -> PeerDestination.Malformed("a peer address is <peer>@<machine>, with one @")
            !peerName.matches(peer) && !sessions.safe(peer) -> PeerDestination.Malformed(
                "before the @ goes the session on that machine: its peer name, seat, session name or session id",
            )
            !machineName.matches(machine) -> PeerDestination.Malformed(
                "after the @ goes the other machine's name, one label such as build-box",
            )
            here(machine) -> PeerDestination.Here(peer)
            else -> PeerDestination.Machine(peer, machine)
        }
    }

    /** Whether [machine] names this machine: the first label of its OS host name. */
    private fun here(machine: String): Boolean {
        val local = localName.lowercase().trimEnd('.').substringBefore('.')
        return machine == local || machine == LOCALHOST
    }
}

/** What another machine's peer route answered: its status and JSON body, or why there was no usable answer, with the
 *  status that stands for it (503 unreachable, 502 an answer that is not a peer route's) and whether the ask was
 *  sent all the same, so what it asked for may have been done there. */
public sealed class TailnetPeerReply {
    public data class Answered(val status: Int, val body: JsonObject) : TailnetPeerReply() {
        /** Why the machine did not do what it was asked, in its own words when it gave any; null when it did, which its
         *  status alone says. */
        public val refusal: String?
            get() = if (status in HttpStatus.OK..HttpStatus.MAX_SUCCESS) {
                null
            } else {
                JsonScalars.strIfString(body["error"]).ifEmpty { "HTTP $status" }
            }
    }

    public data class Unavailable(val status: Int, val reason: String, val sent: Boolean) : TailnetPeerReply()
}

/** One DNS label: what a peer address's `@<machine>` must be. */
internal const val MACHINE_NAME_PATTERN: String = "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$"

/** Why no message goes to another machine: said to whoever addressed one. */
public const val NO_PEER_MACHINES: String =
    "takes no peer messages from this machine: share mode carried them between machines and is removed"

// why: the session on the other machine is named as the local resolution names one (peer name, seat, display name,
// session id, cc-<pid>): letters, digits, spaces and `._:-`, 128 at most, never an `@` or a quote.
private const val PEER_PART_PATTERN = "^[A-Za-z0-9][A-Za-z0-9 ._:-]{0,127}$"
