package splice.head.wire.direct

import kotlinx.serialization.json.JsonObject
import splice.core.turn.ToolSurfaceRules

/** A direct provider owns the tool loop. Bind only this request's door tools, not HTTP round history. */
public fun interface DirectModes {
    public suspend fun offer(
        session: String,
        model: String,
        body: JsonObject,
        policy: ToolSurfaceRules?,
    ): DirectOffer
}

public sealed class DirectOffer {
    public data class Refused(val reason: String) : DirectOffer()

    public data class Ready(
        val request: JsonObject,
        val tools: Map<String, DirectTool> = emptyMap(),
    ) : DirectOffer()
}

public fun interface DirectTool {
    public suspend fun answer(input: JsonObject): DirectAnswer
}

public data class DirectAnswer(val text: String, val error: Boolean)
