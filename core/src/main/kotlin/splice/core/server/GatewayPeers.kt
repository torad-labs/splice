// NEW: peers through the gateway. What the keyed listener hands peer messaging once it has admitted a device key: the
// list of sessions the caller's machine may address, and one message from a session on that machine. The listener
// knows the key and names the device it was issued for; the peer routes behind this never see the key, and the device
// is never a claim the caller makes.
//
//   GET  /gateway/peers        the sessions this gateway's machine runs, each with its `device`
//   POST /gateway/peers/send   {"from"?, "fromSession"?, "to", "text", "id"?, "pid"?, "procStart"?}: one message to a
//                              session on the gateway's machine
//
// Each answer is the status and JSON body the local peer routes answer with: `{"msgId","status","to":{...}}`,
// `{"error"}`, or `{"status":"unavailable","reason"}`.
package splice.core.server

import kotlinx.serialization.json.JsonObject

/** Peer messaging, as the gateway's keyed listener reaches it for the owner's own machines. */
public interface GatewayPeers {
    /** The sessions a caller on [device] may address. */
    public suspend fun list(device: String): GatewayPeerAnswer

    /** A message from a session on [device], the name on the key it arrived with. [body] is the request's JSON object,
     *  or null when it was not one. */
    public suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer
}

/** One answer of the gateway's peer routes: its [status], its JSON [body], and the `Retry-After` seconds a 429
 *  carries. */
public data class GatewayPeerAnswer(val status: Int, val body: JsonObject, val retryAfter: Long? = null)

/** The first path segment of the routes the gateway answers other machines on. */
public const val GATEWAY_ROOT: String = "gateway"

/** The segment after [GATEWAY_ROOT] that peer messaging is under: `/gateway/peers/...`. */
public const val GATEWAY_PEERS_SEGMENT: String = "peers"
