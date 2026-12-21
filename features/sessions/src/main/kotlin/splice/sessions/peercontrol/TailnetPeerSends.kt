// NEW: peers on the tailnet (docs/peers.md, "Message a session on another machine", Dec 21, 2026). Where the send
// route reaches another machine's peers: a target read as `<peer>@<machine>` against this machine's own names, and a
// message posted to that machine's share listener on this machine's share port. The send route holds the seam, so a
// test names a stand-in for the other machine.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import splice.core.util.EnvReader
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.TailnetPeerClient
import splice.share.client.TailnetPeerReply
import splice.share.server.ShareMachine
import splice.share.server.TailnetIdentity
import splice.share.server.TailscaleCli
import splice.upstream.codemode.ProcessDispatchers

/** Another machine's peer routes, as the send route reaches them. */
public interface TailnetPeerSends {
    /** Where [to] sends: this machine, another machine of the tailnet, or nowhere, with why. */
    public suspend fun destination(to: String): PeerDestination

    /** [body] (`{"from", "to", "text", "id"?}`) posted to [machine]'s `POST /peers/send`. */
    public suspend fun send(machine: String, body: JsonObject): TailnetPeerReply
}

/** The real one: Tailscale names this machine, and the other machine's share listener takes the message. */
public class ShareTailnetSends(
    private val parts: PeerParts,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) : TailnetPeerSends {
    private val identity by lazy { TailnetIdentity(TailscaleCli(EnvReader(System::getenv))) }
    private val destinations by lazy {
        PeerDestinations(identity, ShareMachine(parts.log).name())
    }
    private val client by lazy { TailnetPeerClient(io, names = identity) }

    /** A target with no `@` is local at once; one with an `@` may ask Tailscale this machine's name, off the caller's
     *  thread. */
    override suspend fun destination(to: String): PeerDestination =
        if ('@' !in to) PeerDestination.Here(to) else withContext(io) { destinations.route(to) }

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply =
        client.send(machine, parts.services.services().sharePort, body)
}
