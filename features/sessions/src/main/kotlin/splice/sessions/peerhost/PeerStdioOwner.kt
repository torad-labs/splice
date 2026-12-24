package splice.sessions.peerhost

import splice.core.mcp.McpHarness
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.OwnedHarness
import splice.sessions.peer.store.PeerStore
import java.nio.file.Path

// why: register waits up to 10 s for the helper's record (spec 3.2), and revoke up to 5 s before SIGKILL; a webhook
// test waits on the receiver's 10 s timeout. 20 s covers each with room for a loaded machine.
internal const val CALL_TIMEOUT_MS: Int = 20_000

/** Resolves the harness owner and auto-attaches a live Claude Code, agy or Desktop seatd-pipe before opening its peer
 *  credential. */
internal class PeerStdioOwner(
    private val place: PeerStdioPlace,
    private val processes: PeerStdioProcesses,
    private val post: PeerMcpPost,
    private val registerEndpoint: String,
) {
    private val names = PeerAttachNames()
    private val inbox = AgyDesktopInbox()
    private val settings = place.settings

    public fun resolve(): ResolvedPeer {
        // Reopen the store so discovery can see registrations made after stdio was launched.
        val store = PeerStore(settings)
        val agy = processes.agyHarness()
        val claude = if (agy == null) processes.claudeHarness() else null
        val harness = agy?.process ?: claude
        // A peer registered to a process below the harness is this session's own: an agent started inside a Claude Code
        // or Desktop session never sends as that session.
        val own = resolveExisting(store, processes.ancestors().takeWhile { it != harness })
        return when {
            own != null -> ResolvedPeer(own)
            agy != null -> antigravity(store, agy)
            claude != null -> claude(store, claude)
            else -> ResolvedPeer(null)
        }
    }

    private fun antigravity(store: PeerStore, agy: OwnedHarness): ResolvedPeer =
        inbox.find(store, agy) ?: if (agy.program == DESKTOP_PEER_BRIDGE) {
            desktopBridge(store, agy)
        } else {
            standalone(store, agy.process)
        }

    /** `/launch` registers the Claude Code it starts. Claude Desktop's Code tab starts its own, so none of its sessions
     *  had a peer, and each of these tools refused them (Dec 22, 2026): one is registered here as `/launch` would, at
     *  its first call. A session looks for its own peer first, so one inside another never sends as the outer one. */
    private fun claude(store: PeerStore, owner: NativeProcess): ResolvedPeer {
        val existing = resolveExisting(store, listOf(owner))
        return when {
            existing != null -> ResolvedPeer(existing)
            !processes.live(owner) -> ResolvedPeer(null)
            else -> autoAttach(
                store = store,
                owner = owner,
                name = "cc-${owner.pid}",
                nativeInbox = true,
                desktop = null,
                harness = McpHarness.CLAUDE,
            )
        }
    }

    /** Desktop `seatd-pipe` normally attaches in SessionStart; if that hook missed (daemon restart or resume overlap),
     *  auto-attach the live bridge with its native inbox so `splice-peers` self-heals instead of staying unavailable. */
    private fun desktopBridge(store: PeerStore, agy: OwnedHarness): ResolvedPeer {
        val bridge = agy.process
        if (!processes.live(bridge)) return ResolvedPeer(null)
        return autoAttach(
            store = store,
            owner = bridge,
            name = names.build(DESKTOP_PEER_BRIDGE, bridge.pid.toString()),
            nativeInbox = true,
            desktop = agy,
        )
    }

    private fun standalone(store: PeerStore, owner: NativeProcess): ResolvedPeer {
        val existing = resolveExisting(store, listOf(owner))
        return when {
            existing != null -> ResolvedPeer(existing)
            !processes.live(owner) -> ResolvedPeer(null)
            else -> autoAttach(
                store = store,
                owner = owner,
                name = names.build(McpHarness.AGY.wire, owner.pid.toString()),
                nativeInbox = false,
                desktop = null,
            )
        }
    }

    private fun resolveExisting(current: PeerStore, ancestors: List<NativeProcess>): OwnedPeer? {
        val snap = current.snapshot
        val owners = snap.nativeOwners
        val candidates = snap.peers.values.filter { it.name in snap.harnesses || it.name in snap.codexes }
        val namedThread = place.codexThread
        val found = ancestors.firstNotNullOfOrNull { owner ->
            val matching = candidates.filter { owners[it.name] == owner }
            matching.singleOrNull() ?: matching.singleOrNull { snap.codexes[it.name]?.thread == namedThread }
                ?.takeIf { namedThread != null }
        } ?: return null
        val owner = owners[found.name]
        val generation = snap.byKeyHash[found.keySha256]?.generation
        return if (owner != null && generation != null) {
            OwnedPeer(found.name, found.sessionId, owner, current, generation)
        } else {
            null
        }
    }

    private fun autoAttach(
        store: PeerStore,
        owner: NativeProcess,
        name: String,
        nativeInbox: Boolean,
        desktop: OwnedHarness?,
        harness: McpHarness = McpHarness.AGY,
    ): ResolvedPeer {
        val snap = store.snapshot
        if (owner in snap.nativeOwners.values || name in snap.peers) return ResolvedPeer(null)
        val mgmtKey = place.mgmtKey() ?: return ResolvedPeer(null)
        val cwd = place.cwd.toAbsolutePath().normalize().toString()
        val body = PeerRegistrationBody().buildOwned(
            name = name,
            values = mapOf("--cwd" to cwd),
            owner = owner,
            nativeInbox = nativeInbox,
            harness = harness.definition.wire,
        )
        val result = post(registerEndpoint, mgmtKey, body.toString(), CALL_TIMEOUT_MS)
        val registered = if (result is PostReading.Answered && result.reply.status in ControlPlaneClient.OK_RANGE) {
            val fresh = PeerStore(settings)
            if (desktop != null) inbox.find(fresh, desktop)?.owned else resolveExisting(fresh, listOf(owner))
        } else {
            null
        }
        return ResolvedPeer(registered, result)
    }
}

internal data class ResolvedPeer(public val owned: OwnedPeer?, public val failure: PostReading? = null)

internal data class OwnedPeer(
    public val name: String,
    public val sessionId: String,
    public val owner: NativeProcess,
    public val store: PeerStore,
    public val generation: Long,
) {
    public fun key(): String? = store.ownedKeys.read(name, sessionId, owner, generation)
}

/** What a stdio bridge reads from where it runs: the peers' settings folder, the control plane, the management key, the
 *  harness's working folder and its Codex thread. A bridge in its own process reads them from its own environment; the
 *  daemon answering a session's relay supplies its own store and port, and the relay's folder and thread. */
internal data class PeerStdioPlace(
    public val settings: Path,
    public val controlBase: String,
    public val mgmtKey: StdioMgmtKey,
    public val cwd: Path,
    public val codexThread: String?,
)

/** Where a bridge reads the management key it registers an unattached agy or Desktop owner with: absent is null. */
public fun interface StdioMgmtKey {
    public operator fun invoke(): String?
}
