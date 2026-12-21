package splice.app.cli.peer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.app.cli.AdminSupport
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.CodexNames
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.CALL_TIMEOUT_MS
import splice.storage.config.KeyStorePath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal const val PEER_KEY_FILE_ENV: String = "SPLICE_PEER_KEY_FILE"
internal const val PEER_NAME_ENV: String = "SPLICE_PEER_NAME"

/**
 * One control-plane call for `splice peer`: which key it presents, and how the answer becomes an exit code. The
 * management verbs present the management key; the peer verbs present the caller's bound peer key, refusing cross-peer
 * `--as` impersonation from inside a bound session or by an unprivileged caller.
 */
internal class PeerCall(
    private val env: EnvReader,
    private val err: TerminalOutput,
    /** The verb whose name every refusal carries: `splice server` makes its calls through this class too. */
    private val verb: String = "peer",
    private val ownerProcesses: PeerOwnerProcesses = PeerOwnerProcesses(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val codexNames = CodexNames()

    private data class BoundPeer(val name: String, val keyFile: Path, val fromEnvKeyFile: Boolean)

    /** The management key, or null with the reason printed. */
    fun managementKey(): String? = when (val read = AdminSupport.readMgmtKey(env)) {
        is MgmtKeyRead.Present -> read.key
        MgmtKeyRead.Absent -> fail("no management key yet; the daemon mints it on first launch")
        is MgmtKeyRead.Unreadable -> fail("the management key is unreadable: ${read.reason}")
    }

    /**
     * Resolves the peer key while preventing cross-peer impersonation:
     * 1. Inside a bound peer session (kernel ancestor, `SPLICE_PEER_KEY_FILE`, `SPLICE_PEER_NAME`, or
     *    `CODEX_THREAD_ID`), `--as <other>` differing from the bound peer is refused.
     * 2. Outside a bound session (e.g. operator shell), `--as <name>` requires a readable management key.
     */
    fun peerKey(asOption: String?): String? {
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
            AdminSupport.readMgmtKey(env) !is MgmtKeyRead.Present -> fail(
                "cannot act as '$explicit' without a bound peer identity or readable management key " +
                    "(set $PEER_KEY_FILE_ENV or run as an authorized operator)",
            )
            else -> readKeyFile(peerKeyPath(resolvePeerName(explicit)), fromEnvKeyFile = false)
        }
    }

    /** Whether this caller is a bound peer (an owner ancestor, a key file or name in the environment, or a Codex
     *  conversation), whose sends the daemon makes under that peer's name. */
    fun bound(): Boolean = boundPeer() != null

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
    fun settingsDir(): Path = KeyStorePath.defaultPath(env).toAbsolutePath().parent

    /** A call with no body (GET, DELETE, or a POST that carries nothing). */
    fun call(method: String, path: String, bearer: String, waitMs: Int = CALL_TIMEOUT_MS): PeerAnswer =
        answer(ControlPlaneClient.send(url(path), method, bearer, waitMs))

    /** A call with a JSON body. A connection cut after the body went up may have acted, and says so. */
    fun call(
        method: String,
        path: String,
        bearer: String,
        body: JsonObject,
        waitMs: Int = CALL_TIMEOUT_MS,
    ): PeerAnswer =
        when (val read = ControlPlaneClient.withBody(url(path), method, bearer, body.toString(), waitMs)) {
            is PostReading.Answered -> answer(read.reply)
            PostReading.NotConnected -> answer(null)
            PostReading.CutAfterSending -> {
                fail("the daemon stopped answering after the request went up, so it may have run")
                PeerAnswer.Exit(PeerExit.UNREACHABLE)
            }
        }

    private fun answer(reply: ControlReply?): PeerAnswer {
        if (reply == null) {
            fail("the daemon is not answering on :${AdminSupport.controlPort(env)}. Is it running? (splice status)")
            return PeerAnswer.Exit(PeerExit.UNREACHABLE)
        }
        val body = JsonScalars.objectOrNull(json, reply.body)
        if (reply.status in ControlPlaneClient.OK_RANGE) return PeerAnswer.Ok(body ?: JsonObject(emptyMap()))
        val reason = JsonScalars.str(body, "error") ?: "the daemon answered ${reply.status}"
        fail("$reason (${reply.status})")
        return PeerAnswer.Exit(PeerExit.refused(reply.status), body)
    }

    private fun url(path: String): String = "http://127.0.0.1:${AdminSupport.controlPort(env)}$path"

    private fun fail(message: String): String? {
        err.line("splice $verb: $message")
        return null
    }
}
