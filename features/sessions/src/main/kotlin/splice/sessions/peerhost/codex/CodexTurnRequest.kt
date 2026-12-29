package splice.sessions.peerhost.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** The turn/start request a message becomes, whether the shared app-server takes it or a desktop forwards it. */
internal object CodexTurnRequest {
    public fun params(thread: String, clientId: String, text: String): JsonObject = buildJsonObject {
        put(CODEX_THREAD_ID_FIELD, thread)
        put("clientUserMessageId", clientId)
        putJsonArray("input") {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", text)
                    put("text_elements", buildJsonArray { })
                },
            )
        }
    }
}
