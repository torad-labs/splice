// NEW: peers through the gateway. The gateway's side of peer messaging between its owner's machines, as the keyed
// listener reaches it with a device key: the directory of every machine's sessions, and the connection each device
// holds while it is up. The gateway's own machine is one of the machines (GatewayPeerInbox); each other one publishes
// its sessions and is here while it holds its connection (GatewayDevices). So a machine that asks reads who is
// reachable through the gateway now: every session with the device it runs on, alive only while that device is here.
//
// A device publishes what its own list holds, `{"peers": [...]}` as `GET /gateway/peers` answers it, and only what
// another machine may address each session by is kept of it (GatewayPeerEntries).
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerAnswer
import splice.core.server.GatewayPeerStream
import splice.core.server.GatewayPeers
import splice.core.wire.HttpStatus
import splice.share.client.RemotePeer
import splice.share.client.SESSION_SOURCE

/** The gateway's peer routes: [local] is its own machine's sessions and the delivery to them. */
public class GatewayPeerHub(private val local: GatewayPeerInbox) : GatewayPeers {
    private val devices = GatewayDevices()
    private val entries = GatewayPeerEntries()

    /** The gateway machine's sessions, then every device's. */
    override suspend fun list(device: String): GatewayPeerAnswer {
        val here = local.list(device)
        val rows = here.body[PEERS_FIELD] as? JsonArray ?: return here
        val all = JsonArray(rows + devices.sessions().map(::row))
        return here.copy(body = JsonObject(here.body + (PEERS_FIELD to all)))
    }

    override suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer = local.send(device, body)

    override suspend fun publish(device: String, body: JsonObject?): GatewayPeerAnswer {
        val rows = body?.get(PEERS_FIELD) as? JsonArray
        if (rows == null) {
            val refusal = buildJsonObject { put("error", "body must be {\"$PEERS_FIELD\": [{\"name\": …}, …]}") }
            return GatewayPeerAnswer(HttpStatus.BAD_REQUEST, refusal)
        }
        val sessions = entries.of(device, rows).take(PUBLISHED_MAX)
        devices.publish(device, sessions)
        val kept = buildJsonObject {
            put(PEER_DEVICE_FIELD, device)
            put(PEERS_FIELD, sessions.size)
        }
        return GatewayPeerAnswer(HttpStatus.OK, kept)
    }

    override suspend fun open(device: String): GatewayPeerStream = devices.open(device)

    override suspend fun keep(devices: Set<String>) {
        this.devices.keep(devices)
    }

    /** [peer] as the list shows it: what another machine addresses it by, whether it is up, and its device. */
    private fun row(peer: RemotePeer): JsonObject = buildJsonObject {
        put("name", peer.name)
        peer.displayName?.let { put("displayName", it) }
        peer.seat?.let { put("seat", it) }
        peer.sessionId?.let { put("sessionId", it) }
        put("alive", peer.alive)
        peer.transport?.let { put("transport", it) }
        if (peer.sessionId != null) put("source", SESSION_SOURCE)
        put(PEER_DEVICE_FIELD, peer.machine)
    }
}

// why: far past the sessions one machine runs at once (the largest seen is 119), and a bound on what one device can
// make the gateway keep and every other device read.
private const val PUBLISHED_MAX = 512
