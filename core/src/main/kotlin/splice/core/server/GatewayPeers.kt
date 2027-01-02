// NEW: peers through the gateway. What the keyed listener hands peer messaging once it has admitted a device key. A
// device is one of the gateway owner's own machines, named on the key it presents: the listener knows the key and says
// the device, the peer routes behind this never see the key, and the device is never a claim the caller makes.
//
//   PUT  /gateway/peers/sessions  {"peers":[...]}, the rows of the device's own list: the sessions it runs now, in
//                                 place of what it published before
//   GET  /gateway/peers           the sessions of the gateway's machine and of every device, each with its `device`
//   POST /gateway/peers/send      {"from"?, "fromSession"?, "to", "text", "id"?, "pid"?, "procStart"?}: one message to
//                                 a session on the gateway's machine, or, relayed, on another device
//   GET  /gateway/peers/stream    the one connection a device holds to its gateway, as server-sent events: messages
//                                 for its sessions arrive on it
//   POST /gateway/peers/stream    {"delivery", "status", "body", "retryAfter"?}: the device says how the delivery of
//                                 a message it took off its connection went
//
// Each answer is the status and JSON body the local peer routes answer with: `{"msgId","status","to":{...}}`,
// `{"error"}`, or `{"status":"unavailable","reason"}`.
package splice.core.server

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.JsonObject

/** Peer messaging, as the gateway's keyed listener reaches it for the owner's own machines. */
public interface GatewayPeers {
    /** The sessions a caller on [device] may address: the gateway machine's and every device's. */
    public suspend fun list(device: String): GatewayPeerAnswer

    /** A message from a session on [device], the name on the key it arrived with, for a session on the gateway's
     *  machine or on another device. [body] is the request's JSON object, or null when it was not one. */
    public suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer

    /** [device] says which sessions it runs now. */
    public suspend fun publish(device: String, body: JsonObject?): GatewayPeerAnswer

    /** `POST /gateway/peers/stream`: [device] says how a delivery it took off its connection went. */
    public suspend fun outcome(device: String, body: JsonObject?): GatewayPeerAnswer

    /** Opens the connection [device] holds: it is here from now until the stream is closed, and a stream it held
     *  before ends. Null where no peer routes can hold one now. */
    public suspend fun open(device: String): GatewayPeerStream?

    /** [devices] are the ones whose keys are live now: any other is forgotten, its sessions and its stream with it. */
    public suspend fun keep(devices: Set<String>)
}

/** The connection one device holds to its gateway. */
public interface GatewayPeerStream {
    /** What is on its way to the device, each a JSON object the listener writes as one event; closed once the stream
     *  has ended, because the device opened another or its key is no longer live. */
    public val frames: ReceiveChannel<JsonObject>

    /** The device's connection is gone: it is away until it opens another. */
    public fun close()
}

/** One answer of the gateway's peer routes: its [status], its JSON [body], and the `Retry-After` seconds a 429
 *  carries. */
public data class GatewayPeerAnswer(val status: Int, val body: JsonObject, val retryAfter: Long? = null)

/** The first path segment of the routes the gateway answers other machines on. */
public const val GATEWAY_ROOT: String = "gateway"

/** The segment after [GATEWAY_ROOT] that peer messaging is under: `/gateway/peers/...`. */
public const val GATEWAY_PEERS_SEGMENT: String = "peers"
