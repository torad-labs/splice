// NEW: one JSON object of a mod's files read key by key (ModManifestRead), each fault named by where it sits and by its
// key, never by its value.
package splice.mods

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** [obj]'s keys; [where] names the object in a finding ("mod.json", "pages entry 2"). */
internal class ModKeys(private val obj: JsonObject, private val faults: ModFaults, private val where: String) {
    /** A finding for each key outside [known]. */
    fun unknown(known: Set<String>) {
        obj.keys.filterNot { it in known }.forEach { faults.add("$where has a key $it it does not take") }
    }

    /** A required string: null, and a finding, when it is missing or not a string. */
    fun string(key: String): String? {
        if (key !in obj) return null.also { faults.add("$where has no $key") }
        return optionalString(key)
    }

    fun optionalString(key: String): String? {
        val value = obj[key] ?: return null
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: null.also { faults.add("$where's $key is not a string") }
    }

    /** A list of strings, empty when absent; a finding when it is there and is not one. */
    fun strings(key: String): List<String> {
        val value = obj[key] ?: return emptyList()
        val list = (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (list == null || null in list) {
            return emptyList<String>().also { faults.add("$where's $key is not a list of strings") }
        }
        return list.filterNotNull()
    }

    /** An optional value that is one of [choices]. */
    fun choice(key: String, choices: List<String>): String? = optionalString(key)?.also {
        if (it !in choices) faults.add("$where's $key is not ${choices.joinToString(" or ")}")
    }

    fun optionalBoolean(key: String) {
        val value = obj[key] ?: return
        val said = (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        if (said == null) faults.add("$where's $key is not true or false")
    }

    /** An optional whole number, of at least [least] where one is given. */
    fun optionalWhole(key: String, least: Int? = null) {
        val value = obj[key] ?: return
        val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (number == null || number < (least ?: number)) {
            faults.add("$where's $key is not a whole number" + least?.let { " of at least $it" }.orEmpty())
        }
    }

    /** An object whose every value is an object too, by key; a finding for the field or each entry that is not one. */
    fun named(key: String): Map<String, JsonObject> {
        val value = obj[key] ?: return emptyMap()
        val named = value as? JsonObject ?: return emptyMap<String, JsonObject>().also {
            faults.add("$where's $key is not an object")
        }
        return named.mapNotNull { (name, entry) ->
            (entry as? JsonObject)?.let { name to it }
                ?: null.also { faults.add("$key's $name is not an object") }
        }.toMap()
    }

    /** A list's entries, each with its 1-based place, empty when absent. */
    fun entries(key: String): List<Pair<Int, JsonElement>> {
        val value = obj[key] ?: return emptyList()
        val list = value as? JsonArray ?: return emptyList<Pair<Int, JsonElement>>().also {
            faults.add("$where's $key is not a list")
        }
        return list.mapIndexed { index, entry -> index + 1 to entry }
    }

    /** A list of objects, each with its 1-based place, empty when absent; a finding for the list or each entry that
     *  is not an object. */
    fun objects(key: String): List<Pair<Int, JsonObject>> = entries(key).mapNotNull { (place, entry) ->
        (entry as? JsonObject)?.let { place to it }
            ?: null.also { faults.add("$key entry $place is not an object") }
    }
}
