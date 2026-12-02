package splice.sessions.peer.store

import splice.core.mcp.McpHarness

private val RETURN_HELPER_HARNESSES: Set<String> = setOf(
    McpHarness.CLAUDE.definition.wire,
    McpHarness.AGY.definition.wire,
)

/** Separates a peer's inbound inbox from the socket that journals its send receipts. */
public class PeerInboxRouting internal constructor(private val store: PeerStore) {
    /** Native harness inboxes do not write Splice's journal; their Splice sends use an unlisted return socket. */
    public fun usesReturnHelper(name: String): Boolean =
        name in store.nativeInboxes && store.harnesses[name] in RETURN_HELPER_HARNESSES

    public fun runsHelper(name: String): Boolean = name !in store.nativeInboxes || usesReturnHelper(name)
}
