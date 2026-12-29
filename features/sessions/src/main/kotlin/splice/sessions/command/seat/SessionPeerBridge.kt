// NEW: control-plane peer bridge for inspecting native peer attachment, peer-to-peer brief delivery, and stop revoke.
package splice.sessions.command.seat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.FormEncoding
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.LocalDaemon
import splice.daemonclient.PostReading
import splice.sessions.command.peer.PEER_KEY_FILE_ENV
import splice.sessions.command.peer.PEER_NAME_ENV
import splice.storage.config.KeyStorePath
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.Path

internal class HttpPeerControlTransport : PeerControlTransport {
    override fun get(url: String, bearer: String): ControlReply? =
        ControlPlaneClient.send(url, "GET", bearer, PEER_BRIDGE_TIMEOUT_MS)

    override fun post(url: String, bearer: String, jsonBody: String): PostReading =
        ControlPlaneClient.post(url, bearer, jsonBody, PEER_BRIDGE_TIMEOUT_MS)

    override fun delete(url: String, bearer: String): ControlReply? =
        ControlPlaneClient.send(url, "DELETE", bearer, PEER_BRIDGE_TIMEOUT_MS)
}

/** Reads peer attachment state, sends peer-to-peer briefs over `/api/peers/self/send`, and revokes on stop. */
internal class ControlPlanePeerBridge(
    private val env: EnvReader,
    errors: TerminalOutput,
    private val transport: PeerControlTransport = HttpPeerControlTransport(),
) : SessionPeerBridge {
    private val json = SpliceJson.ignoreUnknown
    private val daemon = LocalDaemon(env, errors)

    override fun lookup(name: String): PeerLookupOutcome {
        val key = daemon.key()
        val reply = key?.let { transport.get(daemon.url("/api/peers"), it) }
        return when {
            key == null -> PeerLookupOutcome.Unavailable("management key unavailable")
            reply == null ->
                PeerLookupOutcome.Unavailable("daemon is not answering on :${daemon.controlPort()}")
            reply.status !in ControlPlaneClient.OK_RANGE -> PeerLookupOutcome.Unavailable(errorOf(reply))
            else -> findAttachedPeer(name, reply.body)
        }
    }

    /** The peer is attached once its row says it is up on this machine; the row of a session on another machine names
     *  that machine. */
    private fun findAttachedPeer(name: String, body: String): PeerLookupOutcome {
        val peers = JsonScalars.objectOrNull(json, body)?.get("peers") as? JsonArray
            ?: return PeerLookupOutcome.Unavailable("the daemon's peer list could not be read")
        val match = peers.filterIsInstance<JsonObject>().firstOrNull {
            JsonScalars.str(it, "name") == name && it["machine"] == null && it["alive"] == JsonPrimitive(true)
        }
        return if (match != null) {
            PeerLookupOutcome.Attached(JsonScalars.str(match, "socket"))
        } else {
            PeerLookupOutcome.Pending
        }
    }

    override fun sendAsPeer(target: String, text: String): PeerSendOutcome {
        val key = when (val read = readCallerPeerKey()) {
            is KeyRead.Ok -> read.key
            is KeyRead.Failed -> return PeerSendOutcome.Failed(read.reason)
        }
        val body = buildJsonObject {
            put("to", target)
            put("text", text)
        }
        return when (val reading = transport.post(daemon.url("/api/peers/self/send"), key, body.toString())) {
            is PostReading.Answered -> classifySendReply(reading.reply)
            PostReading.NotConnected ->
                PeerSendOutcome.Failed("daemon is not answering on :${daemon.controlPort()}")
            PostReading.CutAfterSending ->
                PeerSendOutcome.Failed("daemon closed connection before replying")
        }
    }

    override fun revoke(name: String): PeerBridgeOutcome {
        val key = daemon.key() ?: return PeerBridgeOutcome.Skipped("management key unavailable")
        val encoded = FormEncoding.percentEncode(name)
        val reply = transport.delete(daemon.url("/api/peers/$encoded"), key)
            ?: return PeerBridgeOutcome.Skipped("daemon is not answering on :${daemon.controlPort()}")
        return when {
            reply.status in ControlPlaneClient.OK_RANGE -> PeerBridgeOutcome.Ok
            reply.status == HttpURLConnection.HTTP_NOT_FOUND -> PeerBridgeOutcome.NotPresent
            else -> PeerBridgeOutcome.Skipped(errorOf(reply))
        }
    }

    private fun classifySendReply(reply: ControlReply): PeerSendOutcome {
        val obj = JsonScalars.objectOrNull(json, reply.body)
        if (reply.status in ControlPlaneClient.OK_RANGE) {
            return PeerSendOutcome.Sent(JsonScalars.str(obj, "msgId"))
        }
        val reason = JsonScalars.str(obj, "reason")
            ?: JsonScalars.str(obj, "error")
            ?: "daemon answered ${reply.status}"
        val notReady = reply.status == HttpURLConnection.HTTP_NOT_FOUND ||
            reply.status == HttpURLConnection.HTTP_UNAVAILABLE ||
            (reply.status == HttpURLConnection.HTTP_CONFLICT && JsonScalars.str(obj, "status") == "unavailable")
        return if (notReady) PeerSendOutcome.NotReady(reason) else PeerSendOutcome.Failed(reason)
    }

    private fun readCallerPeerKey(): KeyRead {
        val explicitFile = env(PEER_KEY_FILE_ENV)?.takeIf(String::isNotBlank)?.let(Path::of)
        val peerName = env(PEER_NAME_ENV)?.takeIf(String::isNotBlank)
        val path = explicitFile ?: peerName?.let {
            KeyStorePath.defaultPath(env).toAbsolutePath().parent.resolve("peers").resolve(it).resolve("peer.key")
        } ?: return KeyRead.Failed("caller peer key is not configured")
        if (!Files.exists(path)) return KeyRead.Failed("peer key file not found at $path")
        return try {
            val secret = Files.readString(path).trim()
            if (secret.isEmpty()) KeyRead.Failed("peer key file $path is empty") else KeyRead.Ok(secret)
        } catch (e: IOException) {
            KeyRead.Failed("cannot read peer key file $path: ${SafeFailureText.render(e)}")
        }
    }

    private fun errorOf(reply: ControlReply): String {
        val obj = JsonScalars.objectOrNull(json, reply.body)
        return JsonScalars.str(obj, "error") ?: "daemon answered ${reply.status}"
    }

    private sealed class KeyRead {
        data class Ok(val key: String) : KeyRead()

        data class Failed(val reason: String) : KeyRead()
    }
}

// why: matches PeerCall's short control-plane budget while keeping CLI launch responsive.
private const val PEER_BRIDGE_TIMEOUT_MS = 10_000
