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
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.share.client.RemotePeer
import splice.share.client.SESSION_SOURCE

/** The gateway's peer routes: [local] is its own machine's sessions and the delivery to them. */
public class GatewayPeerHub(private val local: GatewayPeerInbox) : GatewayPeers {
    private val deliveries = GatewayDeliveries()
    private val devices = GatewayDevices(deliveries)
    private val relay = GatewayRelay(devices, deliveries)
    private val addressing = PeerAddressing()
    private val entries = GatewayPeerEntries()

    /** The gateway machine's sessions, then every device's. */
    override suspend fun list(device: String): GatewayPeerAnswer {
        val here = local.list(device)
        val rows = here.body[PEERS_FIELD] as? JsonArray ?: return here
        val all = JsonArray(rows + devices.sessions().map(::row))
        return here.copy(body = JsonObject(here.body + (PEERS_FIELD to all)))
    }

    /** A message from a session on [device]. `<name>@<machine>` goes to that machine: here, or down the connection
     *  another device holds. A plain name is a session here first, and, when none here answers to it, the one session
     *  on another device that does. */
    override suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer {
        val to = body?.let(addressing::of) ?: return local.send(device, body)
        val machine = to.substringAfterLast('@', "").lowercase()
        val name = to.substringBeforeLast('@')
        return when {
            '@' !in to -> plain(device, to, body)
            machine == local.machine || machine.isEmpty() || name.isEmpty() -> local.send(device, body)
            else -> relay.send(device, machine, name, body)
        }
    }

    private suspend fun plain(device: String, to: String, body: JsonObject): GatewayPeerAnswer {
        val here = local.send(device, body)
        if (here.status != HttpStatus.NOT_FOUND) return here
        val found = relay.named(device, to)
        return when (found.size) {
            0 -> here
            1 -> relay.send(device, found.single().machine, found.single().target, body)
            else -> relay.choices(to, found)
        }
    }

    /** [device] says how a delivery handed to its connection went. A delivery nobody waits for, or one that went to
     *  another device, is none to answer. */
    override suspend fun outcome(device: String, body: JsonObject?): GatewayPeerAnswer {
        val taken = deliveries.answered(device, body)
        val said = buildJsonObject {
            if (taken) put(DELIVERY_FIELD, JsonScalars.str(body, DELIVERY_FIELD)) else put("error", NO_SUCH_DELIVERY)
        }
        return GatewayPeerAnswer(if (taken) HttpStatus.OK else HttpStatus.NOT_FOUND, said)
    }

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

private const val NO_SUCH_DELIVERY =
    "no delivery under that id waits for this device's answer: it was answered already, or its sender stopped waiting"

// why: far past the sessions one machine runs at once (the largest seen is 119), and a bound on what one device can
// make the gateway keep and every other device read.
private const val PUBLISHED_MAX = 512
