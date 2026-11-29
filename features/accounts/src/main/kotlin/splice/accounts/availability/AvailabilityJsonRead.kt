// Small JsonObject reading helpers shared by AccountAvailability and its JSON codec.
package splice.accounts.availability

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.util.JsonScalars

internal object AvailabilityJsonRead {
    fun nonBlank(obj: JsonObject?, key: String): String? =
        JsonScalars.str(obj, key)?.takeIf(String::isNotBlank)

    fun doubleOf(obj: JsonObject?, key: String): Double? =
        JsonScalars.str(obj, key)?.toDoubleOrNull()

    fun boolOf(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.takeUnless { it is JsonNull || it.isString }?.booleanOrNull

    fun arrayObjects(obj: JsonObject?, key: String): List<JsonObject> =
        (obj?.get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    fun stringList(obj: JsonObject?, key: String): List<String> =
        (obj?.get(key) as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
        }

    fun poolAccountsByLabel(pools: JsonObject?, head: String): Map<String, JsonObject> {
        val pool = (pools?.get(head) as? JsonObject)?.get("account_pool") as? JsonObject ?: return emptyMap()
        return arrayObjects(pool, "accounts").mapNotNull { entry ->
            nonBlank(entry, "label")?.let { it to entry }
        }.toMap()
    }

    fun labelForHead(row: JsonObject, head: String): String? {
        val own = (row["account_labels"] as? JsonObject)?.get(head)?.let(JsonScalars::str)
        return listOf(own, JsonScalars.str(row, "selector_key"), JsonScalars.str(row, "label"))
            .firstOrNull { !it.isNullOrBlank() }
    }

    fun firstBool(a: JsonObject, b: JsonObject?, key: String): Boolean? = boolOf(a, key) ?: boolOf(b, key)

    fun firstLong(a: JsonObject, b: JsonObject?, key: String): Long? =
        JsonScalars.long(a, key) ?: JsonScalars.long(b, key)

    fun firstNonBlank(a: JsonObject, b: JsonObject?, key: String): String? = nonBlank(a, key) ?: nonBlank(b, key)
}
