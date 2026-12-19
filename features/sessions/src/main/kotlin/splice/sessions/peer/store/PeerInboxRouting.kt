package splice.sessions.peer.store

import splice.core.mcp.McpHarness

private val RETURN_HELPER_HARNESSES: Set<String> = setOf(
    McpHarness.CLAUDE.definition.wire,
    McpHarness.AGY.definition.wire,
)

/** Separates a peer's inbound inbox from the socket that journals its send receipts. */
public class PeerInboxRouting internal constructor(private val store: PeerStore) {
    /** Native harness inboxes do not write Splice's journal; their Splice sends use an unlisted return socket. */
    public fun usesReturnHelper(name: String): Boolean = usesReturnHelper(store.snapshot, name)

    public fun usesReturnHelper(snapshot: PeerSnapshot, name: String): Boolean =
        name in snapshot.nativeInboxes && snapshot.harnesses[name] in RETURN_HELPER_HARNESSES

    public fun runsHelper(name: String): Boolean {
        val snap = store.snapshot
        return name !in snap.nativeInboxes || snap.harnesses[name] in RETURN_HELPER_HARNESSES
    }
}
