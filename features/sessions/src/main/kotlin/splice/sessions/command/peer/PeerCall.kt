package splice.sessions.command.peer

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.command.ControlCall
import splice.sessions.peer.codex.CodexNames
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerStore
import splice.storage.config.KeyStorePath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

public const val PEER_KEY_FILE_ENV: String = "SPLICE_PEER_KEY_FILE"
public const val PEER_NAME_ENV: String = "SPLICE_PEER_NAME"

/**
 * The control-plane calls of `splice peer`, and which key each presents. The
 * management verbs present the management key; the peer verbs present the caller's bound peer key, refusing cross-peer
 * `--as` impersonation from inside a bound session or by an unprivileged caller.
 */
public class PeerCall(
    private val env: EnvReader,
    err: TerminalOutput,
    private val ownerProcesses: PeerOwnerProcesses = PeerOwnerProcesses(),
) : ControlCall(env, err, "peer") {
    private val codexNames = CodexNames()

    private data class BoundPeer(val name: String, val keyFile: Path, val fromEnvKeyFile: Boolean)

    /**
     * Resolves the peer key while preventing cross-peer impersonation:
     * 1. Inside a bound peer session (kernel ancestor, `SPLICE_PEER_KEY_FILE`, `SPLICE_PEER_NAME`, or
     *    `CODEX_THREAD_ID`), `--as <other>` differing from the bound peer is refused.
     * 2. Outside a bound session (e.g. operator shell), `--as <name>` requires a readable management key.
     */
    public fun peerKey(asOption: String?): String? {
        val explicit = asOption?.takeIf(String::isNotBlank)
        val bound = boundPeer()
        return when {
            bound != null && explicit != null && !matchesBound(explicit, bound) -> fail(
                "cannot act as '$explicit' from session bound to '${bound.name}'; " +
                    "cross-peer impersonation is not allowed",
            )
            bound != null -> readKeyFile(bound.keyFile, bound.fromEnvKeyFile)
            explicit == null -> fail(
                "--as <name>, $PEER_KEY_FILE_ENV, $PEER_NAME_ENV, an owner-bound harness peer, or a Codex " +
                    "conversation names the peer to act as",
            )
            !managed() -> fail(
                "cannot act as '$explicit' without a bound peer identity or readable management key " +
                    "(set $PEER_KEY_FILE_ENV or run as an authorized operator)",
            )
            else -> readKeyFile(peerKeyPath(resolvePeerName(explicit)), fromEnvKeyFile = false)
        }
    }

    /** Whether this caller is a bound peer (an owner ancestor, a key file or name in the environment, or a Codex
     *  conversation), whose sends the daemon makes under that peer's name. */
    public fun bound(): Boolean = boundPeer() != null

    private fun boundPeer(): BoundPeer? {
        val ancestor = ancestorOwnedPeer()
        if (ancestor != null) return BoundPeer(ancestor, peerKeyPath(ancestor), fromEnvKeyFile = false)
        val envKeyFile = env(PEER_KEY_FILE_ENV)?.takeIf(String::isNotBlank)?.let(Path::of)
        val envName = env(PEER_NAME_ENV)?.takeIf(String::isNotBlank)
        if (envKeyFile != null) {
            val filePeer = envKeyFile.parent?.fileName?.toString()?.takeIf(String::isNotBlank)
            val boundName = envName ?: filePeer ?: envKeyFile.toString()
            return BoundPeer(boundName, envKeyFile, fromEnvKeyFile = true)
        }
        val named = envName ?: env(CODEX_THREAD_ENV)?.let(codexNames::thread)?.let(codexNames::peer)
        return named?.let { BoundPeer(it, peerKeyPath(it), fromEnvKeyFile = false) }
    }

    private fun matchesBound(explicit: String, bound: BoundPeer): Boolean {
        if (explicit == bound.name) return true
        val snap = PeerStore(settingsDir()).snapshot
        val label = snap.labels[bound.name]
        val config = snap.peers[bound.name]
        return explicit == label?.seat || explicit == label?.displayName || explicit == config?.sessionId
    }

    private fun resolvePeerName(query: String): String {
        val snap = PeerStore(settingsDir()).snapshot
        if (query in snap.peers) return query
        val peers = snap.peers.values
        return peers.singleOrNull { it.sessionId == query }?.name
            ?: peers.singleOrNull { snap.labels[it.name]?.seat == query }?.name
            ?: peers.singleOrNull { snap.labels[it.name]?.displayName == query }?.name
            ?: query
    }

    private fun peerKeyPath(name: String): Path =
        settingsDir().resolve("peers").resolve(name).resolve("peer.key")

    private fun readKeyFile(path: Path, fromEnvKeyFile: Boolean): String? {
        if (!Files.exists(path)) {
            return fail(
                if (!fromEnvKeyFile) {
                    "${path.parent?.fileName} is not a registered peer: there is no key file at $path " +
                        "(splice peer list shows them)"
                } else {
                    "no registered peer has the key file $path: it was never registered, or it was revoked"
                },
            )
        }
        return try {
            Files.readString(path).trim().takeIf { it.isNotEmpty() } ?: fail("the peer key file $path is empty")
        } catch (unreadable: IOException) {
            fail("cannot read the peer key file $path: ${SafeFailureText.render(unreadable)}")
        }
    }

    /** The single peer owned by the nearest matching ancestor process in `<settings dir>/peers/`, or null. */
    private fun ancestorOwnedPeer(): String? {
        val owners = PeerStore(settingsDir()).nativeOwners
        if (owners.isEmpty()) return null
        return ownerProcesses.ancestors().firstNotNullOfOrNull { ancestor ->
            owners.entries.filter { it.value == ancestor }.singleOrNull()?.key
        }
    }

    /** `<settings dir>`: the folder holding splice.toml, where `peers/` lives. */
    public fun settingsDir(): Path = KeyStorePath.defaultPath(env).toAbsolutePath().parent
}
