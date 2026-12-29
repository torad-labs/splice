// The upstream events the stream tests share: the JSON parser and the terminal frames.
package splice.dialect.responses.stream

import kotlinx.coroutines.flow.asFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.turn.TurnOutcome

internal fun ev(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

/** A completion whose usage tests read. */
internal val completed = ev(
    """{"type":"response.completed","response":{"id":"r1","usage":{"input_tokens":100,"output_tokens":7}}}""",
)

/** A completion that only ends a summary round. */
internal val roundCompleted = ev(
    """{"type":"response.completed","response":{"id":"r1","usage":{"input_tokens":1,"output_tokens":1}}}""",
)

/** A completion whose terminal repeats none of what was streamed. */
internal val sparseCompleted = ev("""{"type":"response.completed","response":{"status":"completed","output":[]}}""")

/** The three ways a stream ends: "completed", "failed" and "eof". */
internal fun terminalEvents(kind: String): List<JsonObject> = when (kind) {
    "completed" -> listOf(sparseCompleted)
    "failed" -> listOf(
        ev(
            """{"type":"response.failed","response":{"error":{"code":"server_error",""" +
                """"message":"fixture failure"}}}""",
        ),
    )
    "eof" -> emptyList()
    else -> error("unknown fixture ending")
}

/** One round of a fresh translator that emits encrypted reasoning. */
internal suspend fun driveHeldText(events: List<JsonObject>, sink: RecordingSink): TurnOutcome =
    ResponsesStreamTranslator(ctx(emit = true)).driveTurn(events.asFlow(), sink)
