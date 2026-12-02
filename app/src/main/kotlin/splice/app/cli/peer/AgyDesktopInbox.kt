package splice.app.cli.peer

import splice.core.mcp.McpHarness
import splice.sessions.peer.owner.OwnedHarness
import splice.sessions.peer.store.PeerStore

/** Both attach paths use the registered native inbox of the direct launcher, never an inherited peer name. */
internal object AgyDesktopInbox {
    fun find(store: PeerStore, agy: OwnedHarness): ResolvedPeer? {
        val bridge = if (agy.program == DESKTOP_PEER_BRIDGE) agy.process else agy.launcher ?: return null
        val inboxes = store.nativeInboxes.filter { name ->
            store.nativeOwners[name] == bridge && store.harnesses[name] == McpHarness.AGY.definition.wire
        }
        if (inboxes.isEmpty()) return null
        val peer = inboxes.singleOrNull()?.let(store::get)
        return ResolvedPeer(peer?.let { OwnedPeer(it.name, it.sessionId, bridge, store) })
    }
}
