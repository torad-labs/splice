package splice.sessions.peer.store

import splice.sessions.peer.PeerConfig
import splice.sessions.peer.PeerLabel
import splice.sessions.peer.PeerPrincipal
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.NativeProcess

/** Immutable point-in-time view of every peer map, swapped atomically as one generation. */
public data class PeerSnapshot(
    val peers: Map<String, PeerConfig> = emptyMap(),
    val codexes: Map<String, CodexBinding> = emptyMap(),
    val nativeOwners: Map<String, NativeProcess> = emptyMap(),
    val nativeInboxes: Set<String> = emptySet(),
    val harnesses: Map<String, String> = emptyMap(),
    val labels: Map<String, PeerLabel> = emptyMap(),
    val byKeyHash: Map<String, PeerPrincipal> = emptyMap(),
) {
    /** Matches [principal] against the exact active registration and key generation in this snapshot. */
    public fun resolve(principal: PeerPrincipal): PeerConfig? {
        val config = peers[principal.name] ?: return null
        val active = byKeyHash[config.keySha256] ?: return null
        return config.takeIf { active == principal }
    }

    internal fun withPeer(
        file: PeerFile,
        config: PeerConfig,
        codex: CodexBinding?,
        label: PeerLabel?,
    ): PeerSnapshot {
        val name = file.name
        val fileOwner = file.owner?.let { NativeProcess(it.pid, it.procStart, it.pidDomain) }
        val nativeOwner = fileOwner ?: codex?.owner
        val principal = PeerPrincipal(name, config.sessionId, file.generation, config.keyId)
        return PeerSnapshot(
            peers = peers + (name to config),
            codexes = if (codex == null) codexes - name else codexes + (name to codex),
            nativeOwners = if (nativeOwner == null) nativeOwners - name else nativeOwners + (name to nativeOwner),
            nativeInboxes = if (file.nativeInbox) nativeInboxes + name else nativeInboxes - name,
            harnesses = if (file.harness == null) harnesses - name else harnesses + (name to file.harness),
            labels = if (label == null) labels - name else labels + (name to label),
            byKeyHash = byKeyHash.filterValues { it.name != name } + (config.keySha256 to principal),
        )
    }

    internal fun withoutPeer(name: String): PeerSnapshot = PeerSnapshot(
        peers = peers - name,
        codexes = codexes - name,
        nativeOwners = nativeOwners - name,
        nativeInboxes = nativeInboxes - name,
        harnesses = harnesses - name,
        labels = labels - name,
        byKeyHash = byKeyHash.filterValues { it.name != name },
    )
}
