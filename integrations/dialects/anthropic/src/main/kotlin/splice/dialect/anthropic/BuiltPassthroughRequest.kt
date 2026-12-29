package splice.dialect.anthropic

import kotlinx.serialization.json.JsonObject
import splice.core.turn.TurnMeta

public data class BuiltPassthroughRequest(val req: JsonObject, val meta: TurnMeta)
