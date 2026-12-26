// NEW: split from ResponsesWsSession — suffix item disposition for delta classification.
package splice.dialect.responses.websocket

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** Suffix shapes are separate from the session's retained connection state. Unknown ones bail. */
internal object WsSuffixDisposition {
    private enum class Disposition { SERVER_HAS_IT, SEND, BAIL }

    /** An item the server produced and so already holds: reasoning or a call. */
    fun isServerItem(item: JsonObject): Boolean = JsonScalars.str(item[WS_FIELD_TYPE]) in observedServerItems

    fun accept(item: JsonObject, send: MutableList<JsonObject>): Boolean = when (dispositionOf(item)) {
        Disposition.SERVER_HAS_IT -> true
        Disposition.SEND -> {
            send += item
            true
        }
        Disposition.BAIL -> false
    }

    private fun dispositionOf(item: JsonObject): Disposition {
        val type = JsonScalars.str(item[WS_FIELD_TYPE]) ?: item[FIELD_ROLE]?.let { MESSAGE } ?: return Disposition.BAIL
        val assistantMessage = type == MESSAGE && JsonScalars.str(item[FIELD_ROLE]) == "assistant"
        return when {
            assistantMessage -> Disposition.BAIL
            type in observedServerItems -> Disposition.SERVER_HAS_IT
            type in clientNewItems -> Disposition.SEND
            else -> Disposition.BAIL
        }
    }
}
