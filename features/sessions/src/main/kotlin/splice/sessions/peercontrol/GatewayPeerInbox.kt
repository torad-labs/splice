// NEW: peers through the gateway. Peer messaging as the gateway's keyed listener reaches it: a session on another
// machine of the gateway's owner reads which sessions it may address and sends one of them a message. The listener has
// admitted a device key and names the device it was issued for, so the sender a session here is shown is
// `<from>@<device>` by the key and never by the body. Delivery is the local one: the same target resolution, the same
// drivers, the same text limit, `id` idempotence and outcomes as a message from another machine has always had here.
//
// This machine is one of the devices too, under the first label of its own host name: each session it lists carries
// that `device`, and a `to` that ends in `@<that name>` is a session here.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerAnswer
import splice.core.server.GatewayPeers
import splice.core.util.JsonScalars
import splice.share.server.SharePeerAnswer
import splice.share.server.SharePeers

/** The gateway's peer routes over [local], this machine's own sessions and the delivery to them. [host] is this
 *  machine's name as its OS gives it. */
public class GatewayPeerInbox(private val local: SharePeers, host: String) : GatewayPeers {
    /** This machine's name among the owner's devices. */
    private val machine: String = host.lowercase().trimEnd('.').substringBefore('.').ifEmpty { UNNAMED_MACHINE }

    /** This machine's sessions, each with this machine as its `device`, and the names the answer is read by: the
     *  `gateway`, this machine, and the `device` the caller's key names. */
    override suspend fun list(device: String): GatewayPeerAnswer {
        val listed = local.list(device)
        val rows = (listed.body[PEERS_FIELD] as? JsonArray ?: return passed(listed))
            .filterIsInstance<JsonObject>()
            .map { row -> JsonObject(row + (PEER_DEVICE_FIELD to JsonPrimitive(machine))) }
        return GatewayPeerAnswer(
            listed.status,
            buildJsonObject {
                put(GATEWAY_FIELD, machine)
                put(PEER_DEVICE_FIELD, device)
                put(PEERS_FIELD, JsonArray(rows))
            },
        )
    }

    /** A message from a session on [device] to a session here, which `<name>@<this machine>` names too. */
    override suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer =
        passed(local.send(device, body?.let(::addressedHere)))

    /** [body] with the `@<this machine>` taken off its `to`, where the message carries it: at the top, or under
     *  `unconfirmed` for one that may have arrived before. */
    private fun addressedHere(body: JsonObject): JsonObject {
        val repeat = body[REPEAT_FIELD] as? JsonObject
        return if (repeat == null) here(body) else JsonObject(body + (REPEAT_FIELD to here(repeat)))
    }

    private fun here(message: JsonObject): JsonObject {
        val to = JsonScalars.str(message, TO_FIELD)?.trim() ?: return message
        val name = to.substringBeforeLast('@')
        val atThisMachine = '@' in to && to.substringAfterLast('@').lowercase() == machine && name.isNotEmpty()
        return if (atThisMachine) JsonObject(message + (TO_FIELD to JsonPrimitive(name))) else message
    }

    private fun passed(answer: SharePeerAnswer): GatewayPeerAnswer =
        GatewayPeerAnswer(answer.status, answer.body, answer.retryAfter)
}

private const val PEERS_FIELD = "peers"
private const val PEER_DEVICE_FIELD = "device"
private const val GATEWAY_FIELD = "gateway"
private const val TO_FIELD = "to"

// why: a machine whose OS gives it no name still lists its sessions under one, so a caller can address them.
private const val UNNAMED_MACHINE = "gateway"
