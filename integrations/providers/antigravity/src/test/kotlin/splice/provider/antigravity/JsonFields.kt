// The fields of a frame Desktop or agy received, as the suites read them. A JSON null reads as no string at all.
package splice.provider.antigravity

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal object JsonFields {
    fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    fun JsonObject.array(key: String): JsonArray = getValue(key).jsonArray
}
