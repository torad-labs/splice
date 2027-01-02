// NEW: peers through the gateway. A message for a session on another of the owner's machines, relayed: the gateway
// hands it to the connection that machine holds and waits for the machine to say how the delivery to its session
// went. The gateway delivers nothing itself on another machine and keeps nothing for later. A device that is away is
// answered as unavailable at once, and says that no message was dispatched.
//
// What goes down a device's connection for one message:
//
//   event: message   {"delivery": <id>, "device": <the sender's device>, "message": {"from"?, "fromSession"?, "to",
//                    "text", "id"?, ...}}
//
// and the device answers `POST /gateway/peers/stream {"delivery": <id>, "status": <its route's status>, "body": <its
// route's answer>, "retryAfter"?}`. The sender's device is the name on the key its message arrived with, or the
// gateway machine's own name for a session there; the receiving machine shows its session that name and never one the
// message claims. The `to` a device reads names a session of its own: the `@<device>` is taken off here.
//
// The send rate is a sender's own on every machine: 20 at once and 60 a minute for each `<from>@<device>`, counted
// here before a message goes down, and again by the machine that delivers it.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerAnswer
import splice.core.util.JsonScalars
import splice.share.client.RemotePeer

/** Relays between the machines of one gateway: [devices] are the other machines and the connections they hold. */
internal class GatewayRelay(private val devices: GatewayDevices, private val deliveries: GatewayDeliveries) {
    private val rate = PeerSendRate()
    private val addressing = PeerAddressing()

    /** The sessions on a machine other than [from] that [to], a plain name, names. */
    fun named(from: String, to: String): List<RemotePeer> =
        devices.sessions().filter { it.machine != from && it.answers(to) }

    /** [body], a message from a session on [from], handed to [device] for its session [to], and what came of it. */
    suspend fun send(from: String, device: String, to: String, body: JsonObject): GatewayPeerAnswer {
        val sender = "${JsonScalars.str(body, FROM_FIELD) ?: SHELL_SENDER}@$from"
        val wait = rate.take(sender)
        if (wait is SendAllowance.Wait) {
            return answer(PeerReplies.refuse(HttpStatusCode.TooManyRequests, "over the send rate", wait.seconds))
        }
        val delivery = deliveries.begin(device)
        val frame = buildJsonObject {
            put(DELIVERY_FIELD, delivery.id)
            put(PEER_DEVICE_FIELD, from)
            put(RELAYED_MESSAGE_FIELD, addressing.to(body, to))
        }
        val refusal = when (devices.hand(device, frame)) {
            Handed.TAKEN -> return deliveries.outcome(delivery)
            Handed.UNKNOWN -> PeerReplies.unavailable(
                HttpStatusCode.NotFound,
                "no machine named $device holds a device key on this gateway. No message was dispatched.",
            )
            Handed.AWAY -> PeerReplies.unavailable(
                HttpStatusCode.ServiceUnavailable,
                "$device is away: it holds no connection to this gateway now. No message was dispatched.",
            )
            Handed.NOT_READING -> PeerReplies.unavailable(
                HttpStatusCode.ServiceUnavailable,
                "$device is not taking messages off its connection to this gateway. No message was dispatched.",
            )
        }
        deliveries.dropped(delivery)
        return answer(refusal)
    }

    /** A plain name that sessions on more than one machine answer to: each one's address to send to instead. */
    fun choices(to: String, found: List<RemotePeer>): GatewayPeerAnswer = answer(PeerReplies.choices(to, found))

    private fun answer(said: PeerAnswer): GatewayPeerAnswer =
        GatewayPeerAnswer(said.status.value, said.body, said.retryAfter)
}

/** What became of a frame handed to a device: its connection took it, or why it did not. */
internal enum class Handed { TAKEN, AWAY, NOT_READING, UNKNOWN }

internal const val RELAYED_MESSAGE_FIELD: String = "message"
private const val FROM_FIELD = "from"
