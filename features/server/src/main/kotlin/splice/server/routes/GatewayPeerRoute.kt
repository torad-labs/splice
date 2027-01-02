// NEW: peers through the gateway. `/gateway/peers/...` on the keyed listener: peer messaging between the machines of
// the gateway's owner. Only a device key opens it. That key is issued on the gateway's own machine for one machine of
// the owner's (`splice server key create --person <owner-id> --device <name>`), so the device a message is said to
// come from is the name on the key it arrived with and never a claim in its body. A member's key is refused with a
// 403 that names the key that would open it, and a request with no live key never reaches here: the listener answers
// it 401 first (KeyAdmission).
//
//   PUT  /gateway/peers/sessions  the sessions the caller's machine runs now
//   GET  /gateway/peers           the sessions the caller's machine may address, on every machine of the owner's
//   POST /gateway/peers/send      one message from a session on the caller's machine
//   GET  /gateway/peers/stream    the connection the caller's machine holds while it is up (HeldPeerStreams)
//
// Before each of them the peer routes are told which devices hold a live key now, so a device whose key was revoked
// is gone from the list the next time anyone reads it.
//
// A refusal of this listener's own is in its voice, as every other route's is. What the peer routes answer, a
// delivery's outcome or their own refusal, is passed on as they said it (GatewayPeers).
package splice.server.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.server.GATEWAY_PEERS_SEGMENT
import splice.core.server.GATEWAY_ROOT
import splice.core.server.GatewayPeerAnswer
import splice.core.server.GatewayPeers
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.http.CappedBodies
import splice.http.RefusalVoice
import splice.server.caller.KeyAdmission
import splice.server.profile.ServerKey
import splice.server.profile.ServerKeys

/** The peer routes the listener hands `/gateway/peers/...` to ([peers]; null where the daemon runs none), for the
 *  devices [keys] holds a live key for, refusing in [voice]. */
internal class GatewayPeerRoute(
    private val peers: GatewayPeers?,
    private val keys: ServerKeys,
    credentials: KeyAdmission,
    private val voice: RefusalVoice,
) {
    private val bodies = CappedBodies(voice)
    private val held = HeldPeerStreams(credentials, voice)
    private val root = listOf(GATEWAY_ROOT, GATEWAY_PEERS_SEGMENT)

    /** Whether [path] is under `/gateway/peers`. */
    fun asks(path: List<String>): Boolean = path.take(root.size) == root

    /** Ends every connection a device holds here, as the listener stops answering: each device opens its next one on
     *  the daemon that answers then. */
    fun endStreams() {
        held.end()
    }

    /** [path], under `/gateway/peers`, asked with the live [key]: answered for a device key alone. */
    suspend fun answer(call: ApplicationCall, key: ServerKey, path: List<String>) {
        val device = key.device?.takeIf { key.ownersDevice }
            ?: return voice.refuse(call, HttpStatus.FORBIDDEN, MEMBER_KEY_REFUSAL)
        val routes = peers
            ?: return voice.refuse(call, HttpStatus.NOT_FOUND, "this gateway's daemon runs no peer routes")
        routes.keep(keys.liveDevices())
        asked(call, routes, device, "${call.request.httpMethod.value} ${path.drop(root.size).joinToString("/")}")
    }

    /** What [device] asked of [routes]: [ask] is its method and the path after `/gateway/peers`. */
    private suspend fun asked(call: ApplicationCall, routes: GatewayPeers, device: String, ask: String) {
        when (ask) {
            LIST_ASK -> reply(call, routes.list(device))
            STREAM_ASK -> held.hold(call, routes, device)
            SEND_ASK, SESSIONS_ASK, OUTCOME_ASK ->
                body(call)?.let { reply(call, posted(routes, device, ask, it.json)) }
            else -> voice.refuse(call, HttpStatus.NOT_FOUND, "no such path among the gateway's peer routes")
        }
    }

    /** What [routes] answer [body], which [device] sent with [ask]: a message, its sessions, or how a delivery went. */
    private suspend fun posted(
        routes: GatewayPeers,
        device: String,
        ask: String,
        body: JsonObject?,
    ): GatewayPeerAnswer = when (ask) {
        SEND_ASK -> routes.send(device, body)
        SESSIONS_ASK -> routes.publish(device, body)
        else -> routes.outcome(device, body)
    }

    /** What [call] carries, read under [GATEWAY_PEER_BODY_MAX_BYTES]; null once a body too large or too slow was
     *  refused. A body that is no JSON object is the peer routes' to refuse, in the words a local send is refused
     *  in. */
    private suspend fun body(call: ApplicationCall): PeerBody? {
        val bytes = bodies.read(call, GATEWAY_PEER_BODY_MAX_BYTES, GATEWAY_PEER_BODY_READ_MS) ?: return null
        return PeerBody(JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, bytes.decodeToString()))
    }

    private suspend fun reply(call: ApplicationCall, answer: GatewayPeerAnswer) {
        answer.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
        val status = HttpStatusCode.fromValue(answer.status)
        call.respondText(JsonWire.string(answer.body), ContentType.Application.Json, status)
    }
}

/** A request's body as read: its JSON object, or null when it was not one. */
private data class PeerBody(val json: JsonObject?)

// What is asked under `/gateway/peers`, as its method and the path after it: the list, a message posted, the
// sessions a device publishes, the connection it holds, and how a delivery that arrived on it went.
private const val LIST_ASK = "GET "
private const val SEND_ASK = "POST send"
private const val SESSIONS_ASK = "PUT sessions"
private const val STREAM_ASK = "GET stream"
private const val OUTCOME_ASK = "POST stream"

private const val MEMBER_KEY_REFUSAL =
    "the gateway's peer routes are for its owner's own machines, and this key is a member's: a device key opens " +
        "them, issued on the gateway's machine with `splice server key create --person <owner-id> --device <name>`"

// why: a peer's text is at most 32 KiB; JSON can escape each of its bytes to six, so 256 KiB holds every message that
// can be sent, and the sessions one machine publishes, and bounds what one key holder can make this machine read.
private const val GATEWAY_PEER_BODY_MAX_BYTES = 256 * 1024

// why: the thirty seconds the listener's other small bodies are given, so a slow link is not cut short and a stalled
// one does not hold a connection open for long.
private const val GATEWAY_PEER_BODY_READ_MS = 30_000L
