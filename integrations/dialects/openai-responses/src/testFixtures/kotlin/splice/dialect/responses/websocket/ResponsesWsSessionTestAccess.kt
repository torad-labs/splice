// NEW: test-only frame builder (moved from responses-ws-session main: production uses frameAndEpoch).
package splice.dialect.responses.websocket

import kotlinx.serialization.json.JsonObject

internal fun ResponsesWsSession.frameFor(
    key: String,
    request: JsonObject,
    generation: Long,
    compaction: Boolean = false,
): WsFrame = frameAndEpoch(key, request, generation, compaction = compaction).frame
