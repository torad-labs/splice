// NEW: peers on the tailnet (docs/peers.md, "Message a session on another machine", Dec 21, 2026). Where the send
// route reaches another machine's peers: a target read as `<peer>@<machine>` against this machine's own names, and a
// message posted to that machine's share listener on this machine's share port. The send route holds the seam, so a
// test names a stand-in for the other machine.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 7): the same
// seam holds the directory of the sessions on this machine's owner's other machines (RemotePeerDirectory), which the
// lists show as if they ran here and a send by a plain name falls back to when nothing here answers to it. It is
// asked only with `[share] enabled` here: a session there that answers posts to this machine's share listener.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.REMOTE_POLL_MS
import splice.share.client.RemotePeer
import splice.share.client.RemotePeerDirectory
import splice.share.client.RemotePeerReads
import splice.share.client.TailnetPeerClient
import splice.share.client.TailnetPeerReply
import splice.share.client.TailscaleMachines
import splice.share.server.ShareMachine
import splice.share.server.TailnetIdentity
import splice.share.server.TailscaleCli
import splice.upstream.codemode.ProcessDispatchers

/** Another machine's peer routes, as the send route reaches them, and the sessions this machine's owner runs there. */
public interface TailnetPeerSends {
    /** Where [to] sends: this machine, another machine of the tailnet, or nowhere, with why. */
    public suspend fun destination(to: String): PeerDestination

    /** [body] (`{"from", "to", "text", "id"?}`) posted to [machine]'s `POST /peers/send`. */
    public suspend fun send(machine: String, body: JsonObject): TailnetPeerReply

    /** Every session the owner's other machines list now, and the senders heard from lately. */
    public suspend fun directory(): List<RemotePeer>

    /** The sessions on the owner's other machines that [query] names; a miss asks those machines again. */
    public suspend fun remote(query: String): List<RemotePeer>

    /** A message just came from [peer], a named peer or a plain session on its machine: list it now, so a reply by
     *  its name goes back. */
    public fun heard(peer: RemotePeer)
}

/** What another machine's answer to a message says of it. */
internal object TailnetAnswers {
    /** Why the machine did not take the message, in its own words when it gave any; null when it took it, which its
     *  status alone says. */
    fun refusal(answer: TailnetPeerReply.Answered): String? =
        if (answer.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS) {
            null
        } else {
            PeerReplies.string(answer.body, "error") ?: "HTTP ${answer.status}"
        }
}

/** The real one: Tailscale names this machine and lists the owner's others, and their share listeners answer. */
public class ShareTailnetSends(
    private val parts: PeerParts,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) : TailnetPeerSends {
    private val cli by lazy { TailscaleCli(EnvReader(System::getenv)) }
    private val identity by lazy { TailnetIdentity(cli) }
    private val destinations by lazy {
        PeerDestinations(identity, ShareMachine(parts.log).name())
    }
    private val client by lazy { TailnetPeerClient(io, names = identity) }
    private val owned by lazy {
        RemotePeerDirectory(
            TailscaleMachines(cli),
            RemotePeerReads { machine -> client.peers(machine, parts.services.services().sharePort, REMOTE_POLL_MS) },
            io,
        )
    }

    /** A target with no `@` is local at once; one with an `@` may ask Tailscale this machine's name, off the caller's
     *  thread. */
    override suspend fun destination(to: String): PeerDestination =
        if ('@' !in to) PeerDestination.Here(to) else withContext(io) { destinations.route(to) }

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply =
        client.send(machine, parts.services.services().sharePort, body)

    override suspend fun directory(): List<RemotePeer> = if (shared()) owned.peers() else emptyList()

    override suspend fun remote(query: String): List<RemotePeer> = if (shared()) owned.lookup(query) else emptyList()

    override fun heard(peer: RemotePeer) {
        if (shared()) owned.heard(peer)
    }

    /** `[share] enabled` as booted: without it no answer from another machine's session could reach this one. */
    private fun shared(): Boolean = parts.services.services().shareEnabled
}
