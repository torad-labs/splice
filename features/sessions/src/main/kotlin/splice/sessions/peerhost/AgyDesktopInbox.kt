package splice.sessions.peerhost

import splice.core.mcp.McpHarness
import splice.sessions.peer.store.OwnedHarness
import splice.sessions.peer.store.PeerStore

/** Both attach paths use the registered native inbox of the direct launcher, never an inherited peer name. */
internal class AgyDesktopInbox {
    public fun find(store: PeerStore, agy: OwnedHarness): ResolvedPeer? {
        val bridge = if (agy.program == DESKTOP_PEER_BRIDGE) agy.process else agy.launcher ?: return null
        val snap = store.snapshot
        val inboxes = snap.nativeInboxes.filter { name ->
            snap.nativeOwners[name] == bridge && snap.harnesses[name] == McpHarness.AGY.definition.wire
        }
        if (inboxes.isEmpty()) return null
        val peer = inboxes.singleOrNull()?.let { snap.peers[it] }
        val generation = peer?.let { snap.byKeyHash[it.keySha256]?.generation }
        val owned = if (peer != null && generation != null) {
            OwnedPeer(peer.name, peer.sessionId, bridge, store, generation)
        } else {
            null
        }
        return ResolvedPeer(owned)
    }
}
