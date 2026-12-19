package splice.app.cli.peer

import splice.app.cli.AdminSupport
import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.owner.OwnedHarness
import splice.sessions.peer.store.PeerStore
import splice.storage.config.KeyStorePath
import java.nio.file.Path

/** Resolves the harness owner and auto-attaches live agy or Desktop seatd-pipe before opening its peer credential. */
internal class PeerStdioOwner(
    private val place: PeerStdioPlace,
    private val processes: PeerStdioProcesses,
    private val post: PeerMcpPost,
    private val registerEndpoint: String,
) {
    private val settings = place.settings

    fun resolve(): ResolvedPeer {
        // Reopen the store so discovery can see registrations made after stdio was launched.
        val store = PeerStore(settings)
        val agy = processes.agyHarness() ?: return ResolvedPeer(resolveExisting(store, processes.ancestors()))
        val owner = agy.process
        return AgyDesktopInbox.find(store, agy) ?: if (agy.program == DESKTOP_PEER_BRIDGE) {
            desktopBridge(store, agy)
        } else {
            standalone(store, owner)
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
            name = PeerAttachNames.build(DESKTOP_PEER_BRIDGE, bridge.pid.toString()),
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
                name = PeerAttachNames.build(McpHarness.AGY.wire, owner.pid.toString()),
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
    ): ResolvedPeer {
        val snap = store.snapshot
        if (owner in snap.nativeOwners.values || name in snap.peers) return ResolvedPeer(null)
        val mgmtKey = place.mgmtKey() ?: return ResolvedPeer(null)
        val cwd = place.cwd.toAbsolutePath().normalize().toString()
        val body = PeerRegistrationBody.buildOwned(
            name = name,
            values = mapOf("--cwd" to cwd),
            owner = owner,
            nativeInbox = nativeInbox,
            harness = McpHarness.AGY.definition.wire,
        )
        val result = post(registerEndpoint, mgmtKey, body.toString(), CALL_TIMEOUT_MS)
        val registered = if (result is PostReading.Answered && result.reply.status in ControlPlaneClient.OK_RANGE) {
            val fresh = PeerStore(settings)
            if (desktop != null) AgyDesktopInbox.find(fresh, desktop)?.owned else resolveExisting(fresh, listOf(owner))
        } else {
            null
        }
        return ResolvedPeer(registered, result)
    }
}

internal data class ResolvedPeer(val owned: OwnedPeer?, val failure: PostReading? = null)

internal data class OwnedPeer(
    val name: String,
    val sessionId: String,
    val owner: NativeProcess,
    val store: PeerStore,
    val generation: Long,
) {
    fun key(): String? = store.ownedKeys.read(name, sessionId, owner, generation)
}

/** What a stdio bridge reads from where it runs: the peers' settings folder, the control plane, the management key, the
 *  harness's working folder and its Codex thread. A bridge in its own process reads them from its own environment; the
 *  daemon answering a session's relay supplies its own store and port, and the relay's folder and thread. */
internal class PeerStdioPlace(
    env: EnvReader,
    val settings: Path = KeyStorePath.defaultPath(env).toAbsolutePath().parent,
    val controlBase: String = "http://127.0.0.1:${AdminSupport.controlPort(env)}",
    val mgmtKey: StdioMgmtKey = StdioMgmtKey { (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key },
    val cwd: Path = Path.of(""),
    val codexThread: String? = env(CODEX_THREAD_ENV),
)

/** Where a bridge reads the management key it registers an unattached agy or Desktop owner with: absent is null. */
internal fun interface StdioMgmtKey {
    operator fun invoke(): String?
}
