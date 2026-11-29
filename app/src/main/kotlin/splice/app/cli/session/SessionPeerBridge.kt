// NEW: control-plane peer bridge for inspecting native peer attachment, peer-to-peer brief delivery, and stop revoke.
package splice.app.cli.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.cli.AdminSupport
import splice.app.cli.peer.PEER_KEY_FILE_ENV
import splice.app.cli.peer.PEER_NAME_ENV
import splice.core.config.KeyStorePath
import splice.core.util.EnvReader
import splice.core.util.FormEncoding
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
    private val env: EnvReader = EnvReader(System::getenv),
    private val transport: PeerControlTransport = HttpPeerControlTransport(),
) : SessionPeerBridge {
    private val json = Json { ignoreUnknownKeys = true }

    override fun lookup(name: String): PeerLookupOutcome {
        val key = readMgmtKey()
        val reply = key?.let { transport.get(url("/api/peers"), it) }
        return when {
            key == null -> PeerLookupOutcome.Unavailable("management key unavailable")
            reply == null ->
                PeerLookupOutcome.Unavailable("daemon is not answering on :${AdminSupport.controlPort(env)}")
            reply.status !in ControlPlaneClient.OK_RANGE -> PeerLookupOutcome.Unavailable(errorOf(reply))
            else -> findAttachedPeer(name, reply.body)
        }
    }

    private fun findAttachedPeer(name: String, body: String): PeerLookupOutcome {
        val peers = JsonScalars.objectOrNull(json, body)?.get("peers") as? JsonArray
        val match = peers?.mapNotNull { it as? JsonObject }?.firstOrNull { JsonScalars.str(it, "name") == name }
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
        return when (val reading = transport.post(url("/api/peers/self/send"), key, body.toString())) {
            is PostReading.Answered -> classifySendReply(reading.reply)
            PostReading.NotConnected ->
                PeerSendOutcome.Failed("daemon is not answering on :${AdminSupport.controlPort(env)}")
            PostReading.CutAfterSending ->
                PeerSendOutcome.Failed("daemon closed connection before replying")
        }
    }

    override fun revoke(name: String): PeerBridgeOutcome {
        val key = readMgmtKey() ?: return PeerBridgeOutcome.Skipped("management key unavailable")
        val encoded = FormEncoding.percentEncode(name)
        val reply = transport.delete(url("/api/peers/$encoded"), key)
            ?: return PeerBridgeOutcome.Skipped("daemon is not answering on :${AdminSupport.controlPort(env)}")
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

    private fun readMgmtKey(): String? = when (val read = AdminSupport.readMgmtKey(env)) {
        is MgmtKeyRead.Present -> read.key
        MgmtKeyRead.Absent, is MgmtKeyRead.Unreadable -> null
    }

    private fun readCallerPeerKey(): KeyRead {
        val explicitFile = env(PEER_KEY_FILE_ENV)?.takeIf(String::isNotBlank)?.let(Path::of)
        val peerName = env(PEER_NAME_ENV)?.takeIf(String::isNotBlank)
        val path = explicitFile ?: peerName?.let {
            KeyStorePath.defaultPath(env).toAbsolutePath().parent.resolve("peers").resolve(it).resolve("peer.key")
        } ?: return KeyRead.Failed("caller peer key is not configured")
        return try {
            val secret = Files.readString(path).trim()
            if (secret.isEmpty()) KeyRead.Failed("peer key file $path is empty") else KeyRead.Ok(secret)
        } catch (_: NoSuchFileException) {
            KeyRead.Failed("peer key file not found at $path")
        } catch (e: IOException) {
            KeyRead.Failed("cannot read peer key file $path: ${SafeFailureText.render(e)}")
        }
    }

    private fun url(path: String): String = "http://127.0.0.1:${AdminSupport.controlPort(env)}$path"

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
