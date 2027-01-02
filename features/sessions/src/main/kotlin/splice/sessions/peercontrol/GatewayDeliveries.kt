// NEW: peers through the gateway. The messages a gateway has handed to a device's connection and not yet heard the
// outcome of. A device answers each one it takes off its connection with how the delivery to its session went, on
// `POST /gateway/peers/stream`, since the connection itself only carries what goes down. The sender's request waits
// here for that answer, for [RELAY_WAIT_MS] at most.
//
// What the sender is told when no outcome comes says what is known. A device that is away was handed nothing, so its
// answer is `unavailable` and says no message was dispatched. A device that took the message and then went quiet, or
// whose connection ended before it answered, may have delivered it: the answer is a 502 that says so, which is the
// status a local send answers a delivery that failed part way with, and the sender's next try under the same `id`
// reaches a session at most once.
package splice.sessions.peercontrol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerAnswer
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The deliveries in flight to the devices of one gateway. */
internal class GatewayDeliveries {
    private val waiting = ConcurrentHashMap<String, Waiting>()

    /** One delivery handed to [device], and the answer its sender waits for. */
    private data class Waiting(val device: String, val answer: CompletableDeferred<GatewayPeerAnswer>)

    /** A delivery to [device] that is about to be handed to its connection. */
    fun begin(device: String): Delivery {
        val id = UUID.randomUUID().toString()
        waiting[id] = Waiting(device, CompletableDeferred())
        return Delivery(id, device)
    }

    /** [delivery] was never handed over: nobody waits for it. */
    fun dropped(delivery: Delivery) {
        waiting.remove(delivery.id)
    }

    /** What [delivery]'s device said of it, or that it has not said, once [RELAY_WAIT_MS] have passed. */
    suspend fun outcome(delivery: Delivery): GatewayPeerAnswer {
        val held = waiting[delivery.id] ?: return unconfirmed(delivery.device, "its connection ended")
        try {
            return withTimeoutOrNull(RELAY_WAIT_MS) { held.answer.await() }
                ?: unconfirmed(delivery.device, "it has not said how the delivery went")
        } finally {
            waiting.remove(delivery.id)
        }
    }

    /** [device] says how a delivery went: `{"delivery", "status", "body", "retryAfter"?}`. Whether anyone waited for
     *  it; a delivery handed to another device is none of [device]'s to answer. */
    fun answered(device: String, said: JsonObject?): Boolean {
        val id = said?.let { JsonScalars.str(it, DELIVERY_FIELD) } ?: return false
        val held = waiting[id]?.takeIf { it.device == device } ?: return false
        val status = (said[OUTCOME_STATUS_FIELD] as? JsonPrimitive)?.intOrNull
            ?.takeIf { it in HttpStatus.MIN_CODE..HttpStatus.MAX_CODE }
        val body = said[OUTCOME_BODY_FIELD] as? JsonObject
        val answer = if (status == null || body == null) {
            unconfirmed(device, "it answered something that is no outcome")
        } else {
            GatewayPeerAnswer(status, body, (said[OUTCOME_RETRY_FIELD] as? JsonPrimitive)?.longOrNull)
        }
        return held.answer.complete(answer)
    }

    /** [device]'s connection ended: each delivery handed to it and not yet answered may have arrived. */
    fun lost(device: String) {
        waiting.values.filter { it.device == device }
            .forEach { it.answer.complete(unconfirmed(device, "its connection ended")) }
    }

    private fun unconfirmed(device: String, why: String): GatewayPeerAnswer {
        val reason = "$device took the message and $why. It may have arrived. Nothing more was dispatched."
        return GatewayPeerAnswer(
            HttpStatus.BAD_GATEWAY,
            buildJsonObject {
                put("status", UNAVAILABLE_STATUS)
                put("reason", reason)
                put("error", reason)
            },
        )
    }
}

/** One delivery in flight: the [id] its device answers it under, and that [device]. */
internal data class Delivery(val id: String, val device: String)

internal const val DELIVERY_FIELD: String = "delivery"
internal const val OUTCOME_STATUS_FIELD: String = "status"
internal const val OUTCOME_BODY_FIELD: String = "body"
internal const val OUTCOME_RETRY_FIELD: String = "retryAfter"

// why: a delivery to a session's inbox answers within a second or two; fifteen seconds covers a slow link both ways
// and still answers the sender well inside the thirty seconds its own client waits.
private const val RELAY_WAIT_MS = 15_000L
