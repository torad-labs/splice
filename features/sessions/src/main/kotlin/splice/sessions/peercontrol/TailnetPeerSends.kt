// NEW: peers on another machine (docs/peers.md, "Message a session on another machine", Dec 21, 2026). Where the send
// route reaches another machine's peers: a target read as `<peer>@<machine>` against this machine's own name, a
// message sent on to that machine, and the directory of the sessions on this machine's owner's other machines, which
// the lists show as if they ran here and a send by a plain name falls back to when nothing here answers to it. The
// send route holds the seam, so a test names a stand-in for the other machine.
//
// Jan 2, 2027: share mode was what carried a message to another machine (its share listener, found through
// Tailscale), and is removed. Until something else carries one, the seam is held by LocalPeerSends: an address is
// still read, no other machine lists a session, and a message for one is answered as unavailable.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonObject
import splice.core.wire.HttpStatus
import splice.share.client.NO_PEER_MACHINES
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.share.server.ShareMachine

/** Another machine's peer routes, as the send route reaches them, and the sessions this machine's owner runs there. */
public interface TailnetPeerSends {
    /** Where [to] sends: this machine, another machine, or nowhere, with why. */
    public suspend fun destination(to: String): PeerDestination

    /** [body] (`{"from", "to", "text", "id"?, "pid"?, "procStart"?}`, or `{"from", "unconfirmed": {…}}` with all but
     *  `from` inside for one that may have arrived before) sent on to [machine]. */
    public suspend fun send(machine: String, body: JsonObject): TailnetPeerReply

    /** Every session the owner's other machines list now, and the senders heard from lately. */
    public suspend fun directory(): List<RemotePeer>

    /** The sessions on the owner's other machines that [query] names; a miss asks those machines again. */
    public suspend fun remote(query: String): List<RemotePeer>

    /** A message just came from [peer], a named peer or a plain session on its machine: list it now, so a reply by
     *  its name goes back. */
    public fun heard(peer: RemotePeer)
}

/** The one this build has: nothing carries a message to another machine, so none lists a session and a message for
 *  one is answered as unavailable, never sent. */
public class LocalPeerSends(private val parts: PeerParts) : TailnetPeerSends {
    private val destinations by lazy { PeerDestinations(ShareMachine(parts.log).name()) }

    override suspend fun destination(to: String): PeerDestination =
        if ('@' !in to) PeerDestination.Here(to) else destinations.route(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply =
        TailnetPeerReply.Unavailable(HttpStatus.SERVICE_UNAVAILABLE, "$machine $NO_PEER_MACHINES", sent = false)

    override suspend fun directory(): List<RemotePeer> = emptyList()

    override suspend fun remote(query: String): List<RemotePeer> = emptyList()

    override fun heard(peer: RemotePeer) {
        // No machine lists its sessions here, so there is no directory for a sender to go into.
    }
}
