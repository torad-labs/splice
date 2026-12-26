package splice.core.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** An unrecognized flag is not false: e.g. a misspelled trace setting must not turn off history. */
public object BoolKnobWords {
    public fun of(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> null
    }
}

/** Only scalar values reach the layer parsers. JSON null is absence, never the literal string "null". */
public object ConfigCoercion {
    public fun jsonScalar(el: JsonElement): Any? = when (el) {
        is JsonNull -> null
        is JsonPrimitive -> el.booleanOrNull ?: el.longOrNull ?: el.content
        is JsonObject, is JsonArray -> null
    }

    public fun coerce(knob: Knob, raw: String?): Any? = raw?.trim()?.let(knob.rule::parse)
}
