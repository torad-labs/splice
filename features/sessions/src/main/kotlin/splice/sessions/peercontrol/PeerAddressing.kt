// NEW: peers through the gateway. Where a message's `to` is: at the top of its body, or, for one that may have arrived
// before, under `unconfirmed` with everything but its sender. The gateway reads it to tell which machine a message is
// for and rewrites it to the name that machine's own resolution reads.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** Reads and rewrites the `to` of a peer message's body. */
internal class PeerAddressing {
    /** The `to` [body] carries, with no space at either end; null when it carries none. */
    fun of(body: JsonObject): String? = JsonScalars.str(message(body), TO_FIELD)?.trim()?.takeIf { it.isNotEmpty() }

    /** [body] with [to] as its `to`. */
    fun to(body: JsonObject, to: String): JsonObject {
        val repeat = body[REPEAT_FIELD] as? JsonObject
            ?: return JsonObject(body + (TO_FIELD to JsonPrimitive(to)))
        return JsonObject(body + (REPEAT_FIELD to JsonObject(repeat + (TO_FIELD to JsonPrimitive(to)))))
    }

    private fun message(body: JsonObject): JsonObject = body[REPEAT_FIELD] as? JsonObject ?: body
}
