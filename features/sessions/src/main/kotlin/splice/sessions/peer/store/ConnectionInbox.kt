// NEW: sessions on the owner's machines, as if local (docs/peers.md, "Sessions on your other machines", Dec 21, 2026).
// What an inbox socket's accept loop (PeerInboxServer) hands its frames to, named apart from the one inbox it took
// before: a peer helper's journal (PeerInbox) is one, and the daemon's stand-in for a session on another machine,
// which forwards each message there, is the other.
package splice.sessions.peer.store

/** Confirm the local journal write, not forwarding, reading or starting a turn. */
public fun interface JournalAck {
    public suspend operator fun invoke(id: String)
}

/** A handler for each connection, by whether it presented the socket's token, and the answer to a message that came
 *  behind a wrong one. */
public interface ConnectionInbox {
    public fun forConnection(tokenPresented: Boolean, saved: JournalAck): InboxHandler

    public suspend fun onDenied(frame: InboundFrame.Message)
}
