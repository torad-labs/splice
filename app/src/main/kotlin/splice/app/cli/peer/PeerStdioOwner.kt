package splice.app.cli.peer

import splice.app.cli.AdminSupport
import splice.core.config.KeyStorePath
import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerStore
import java.nio.file.Path

/** Resolves the harness owner and registers standalone agy before opening its peer credential. */
internal class PeerStdioOwner(
    private val env: EnvReader,
    private val processes: PeerStdioProcesses,
    private val post: PeerMcpPost,
    private val registerEndpoint: String,
) {
    private val settings = KeyStorePath.defaultPath(env).toAbsolutePath().parent

    fun resolve(): ResolvedPeer {
        // Reopen the store so discovery can see registrations made after stdio was launched.
        val store = PeerStore(settings)
        val agy = processes.agyHarness() ?: return ResolvedPeer(resolveExisting(store, processes.ancestors()))
        val owner = agy.process
        val bridge = if (agy.program == DESKTOP_PEER_BRIDGE) owner else agy.launcher
        return desktopInbox(store, bridge) ?: if (agy.program == DESKTOP_PEER_BRIDGE) {
            ResolvedPeer(null)
        } else {
            standalone(store, owner)
        }
    }

    private fun desktopInbox(store: PeerStore, bridge: NativeProcess?): ResolvedPeer? {
        if (bridge == null) return null
        val inboxes = store.nativeInboxes.filter { name ->
            store.nativeOwners[name] == bridge && store.harnesses[name] == McpHarness.AGY.definition.wire
        }
        if (inboxes.isEmpty()) return null
        val peer = inboxes.singleOrNull()?.let(store::get)
        return ResolvedPeer(peer?.let { OwnedPeer(it.name, it.sessionId, bridge, store) })
    }

    private fun standalone(store: PeerStore, owner: NativeProcess): ResolvedPeer {
        val existing = resolveExisting(store, listOf(owner))
        return when {
            existing != null -> ResolvedPeer(existing)
            !processes.live(owner) -> ResolvedPeer(null)
            else -> autoAttachStandaloneAgy(store, owner)
        }
    }

    private fun resolveExisting(current: PeerStore, ancestors: List<NativeProcess>): OwnedPeer? {
        val owners = current.nativeOwners
        val candidates = current.list().filter { it.name in current.harnesses || it.name in current.codexThreads }
        val namedThread = env(CODEX_THREAD_ENV)
        val match = ancestors.firstNotNullOfOrNull { owner ->
            val matching = candidates.filter { owners[it.name] == owner }
            matching.singleOrNull() ?: matching.singleOrNull { current.codexThreads[it.name]?.thread == namedThread }
                ?.takeIf { namedThread != null }
        } ?: return null
        val owner = owners[match.name] ?: return null
        return OwnedPeer(match.name, match.sessionId, owner, current)
    }

    /** Standalone `agy` CLI has no SessionStart hook; auto-attach its live ancestor once so `splice-peers` works. */
    private fun autoAttachStandaloneAgy(store: PeerStore, owner: NativeProcess): ResolvedPeer {
        val name = PeerAttachNames.build(McpHarness.AGY.wire, owner.pid.toString())
        if (owner in store.nativeOwners.values || store.get(name) != null) return ResolvedPeer(null)
        val mgmtKey = (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key ?: return ResolvedPeer(null)
        val cwd = Path.of("").toAbsolutePath().normalize().toString()
        val body = PeerRegistrationBody.buildOwned(
            name = name,
            values = mapOf("--cwd" to cwd),
            owner = owner,
            nativeInbox = false,
            harness = McpHarness.AGY.definition.wire,
        )
        val result = post(registerEndpoint, mgmtKey, body.toString(), CALL_TIMEOUT_MS)
        val registered = if (result is PostReading.Answered && result.reply.status in ControlPlaneClient.OK_RANGE) {
            resolveExisting(PeerStore(settings), listOf(owner))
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
) {
    fun key(): String? = store.ownedKeys.read(name, sessionId, owner)
}
