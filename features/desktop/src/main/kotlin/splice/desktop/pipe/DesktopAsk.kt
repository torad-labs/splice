// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 5). What a line Claude Desktop writes to a Code
// tab session asks of the pipe: the `initialize` it keeps to replay to the next program, the `set_model` that may
// switch the program, or nothing of the pipe's (every other line, which it only passes on).
package splice.desktop.pipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars

/** What one of Desktop's lines asks of the pipe. */
public sealed class DesktopAsk {
    /** The session's `initialize` request, replayed to every program a switch starts. */
    public data object Initialize : DesktopAsk()

    /** A request to run the session on [model] from now on. */
    public data class SetModel(public val model: String, public val requestId: String = "") : DesktopAsk() {
        /** Reply to a switch the pipe could not forward, leaving the original program running. */
        public fun failed(reason: String): JsonObject = buildJsonObject {
            put("type", "control_response")
            putJsonObject("response") {
                put("request_id", requestId)
                put("subtype", "error")
                put("error", reason)
            }
        }
    }

    /** Anything else, the program's alone. */
    public data object Other : DesktopAsk()
}

/** Reads what a Desktop line asks of the pipe. */
public class DesktopAskReader {
    public fun of(line: String): DesktopAsk {
        val message = JsonScalars.objectOrNull(Json, line) ?: return DesktopAsk.Other
        if (JsonScalars.str(message, "type") != CONTROL_REQUEST) return DesktopAsk.Other
        val request = message["request"] as? JsonObject
        return when (JsonScalars.str(request, "subtype")) {
            "initialize" -> DesktopAsk.Initialize
            "set_model" -> JsonScalars.str(request, "model")?.takeIf(String::isNotBlank)?.let {
                DesktopAsk.SetModel(it, JsonScalars.str(message, "request_id").orEmpty())
            } ?: DesktopAsk.Other
            else -> DesktopAsk.Other
        }
    }
}

private const val CONTROL_REQUEST = "control_request"
