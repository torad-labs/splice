// NEW: server mode (docs/specs/server-mode.md, F8). Who sent a piece of Claude Code's telemetry, written by the server on
// every resource of an OTLP export request. A client's own value for any of the stamp's keys is dropped, whatever it
// claimed, and the server's put in its place; every other attribute, every record and every byte the stamp does not
// own is kept as the client sent it. A request is stamped in the encoding it came in: OTLP/JSON here, protobuf in
// ProtoStamp.
package splice.server.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.topology.OtlpIdentityAttributes
import splice.core.topology.PersonEmails
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars

/** The relay's resource attributes in either encoding. A null lane value still reserves the key. */
internal class ResourceStamp(
    person: String,
    team: String?,
    names: OtlpIdentityAttributes,
    lanes: Map<String, String?> = emptyMap(),
) {
    private val identityKeys = DEFAULT_IDENTITY_NAMES + listOf(names.person, names.email, names.team)
    private val laneKeys = lanes.keys.mapTo(HashSet()) { it.lowercase() }

    val written: List<Pair<String, String>> = listOfNotNull(
        names.person to person,
        person.takeIf { PersonEmails.read(it) != null }?.let { names.email to it },
        team?.let { names.team to it },
    ) + lanes.mapNotNull { (key, value) -> value?.let { key to it } }

    fun owns(key: String): Boolean = key in identityKeys || (laneKeys.isNotEmpty() && key.lowercase() in laneKeys)
}

/** The OTLP signals a relay takes, each by its path segment and its camelCase and snake_case JSON envelope keys. */
internal enum class OtlpSignal(
    val segment: String,
    val jsonResources: String,
    val snakeResources: String,
) {
    LOGS("logs", "resourceLogs", "resource_logs"),
    METRICS("metrics", "resourceMetrics", "resource_metrics"),
    TRACES("traces", "resourceSpans", "resource_spans"),
}

/** Stamps an OTLP/JSON export request, canonicalizing camelCase and snake_case envelopes and rejecting anything else. */
internal class JsonStamp {
    /** [body], a JSON request of [signal], with [stamp] on each resource; null when it is no such request. */
    fun stamped(signal: OtlpSignal, body: ByteArray, stamp: ResourceStamp): ByteArray? {
        val entries = parsed(body)?.let { resourceEntries(signal, it) } ?: return null
        val stamped = stampEntries(entries, stamp) ?: return null
        return JsonObject(mapOf(signal.jsonResources to JsonArray(stamped))).toString().encodeToByteArray()
    }

    private fun parsed(body: ByteArray): JsonObject? = try {
        JsonScalars.strictObjectOrNull(Json, body.decodeToString(throwOnInvalidSequence = true))
    } catch (failure: CharacterCodingException) {
        HandledFailures.record("resource_stamp.decode_utf8", failure)
        null
    }

    private fun resourceEntries(signal: OtlpSignal, root: JsonObject): List<JsonObject>? {
        val hasCamel = signal.jsonResources in root
        val hasSnake = signal.snakeResources in root
        val validEnvelope = root.size == 1 && hasCamel != hasSnake
        val key = if (hasCamel) signal.jsonResources else signal.snakeResources
        val array = if (validEnvelope) root[key] as? JsonArray else null
        return array?.let(::objectElements)
    }

    private fun stampEntries(entries: List<JsonObject>, stamp: ResourceStamp): List<JsonElement>? {
        val stamped = ArrayList<JsonElement>(entries.size)
        for (entry in entries) {
            val next = stampedOne(entry, stamp) ?: return null
            stamped.add(next)
        }
        return stamped
    }

    /** One of a request's resource entries (a `ResourceLogs`, `ResourceMetrics` or `ResourceSpans`), stamped. */
    private fun stampedOne(entry: JsonObject, stamp: ResourceStamp): JsonObject? {
        val resource = resourceObject(entry) ?: return null
        val kept = resourceAttributes(resource)?.let { keepUnowned(it, stamp) } ?: return null
        val written = stamp.written.map { (key, value) ->
            buildJsonObject {
                put("key", key)
                putJsonObject("value") { put("stringValue", value) }
            }
        }
        val stamped = JsonObject(resource + (ATTRIBUTES to JsonArray(kept + written)))
        return JsonObject(entry + (RESOURCE_KEY to stamped))
    }

    private fun resourceObject(entry: JsonObject): JsonObject? = when (val value = entry[RESOURCE_KEY]) {
        null, JsonNull -> JsonObject(emptyMap())
        is JsonObject -> value
        is JsonArray, is JsonPrimitive -> null
    }

    private fun resourceAttributes(resource: JsonObject): List<JsonObject>? = when (val value = resource[ATTRIBUTES]) {
        null, JsonNull -> emptyList()
        is JsonArray -> objectElements(value)
        is JsonObject, is JsonPrimitive -> null
    }

    private fun objectElements(array: JsonArray): List<JsonObject>? =
        array.mapNotNull { it as? JsonObject }.takeIf { it.size == array.size }

    private fun keepUnowned(attributes: List<JsonObject>, stamp: ResourceStamp): List<JsonObject>? {
        val kept = ArrayList<JsonObject>(attributes.size)
        for (attribute in attributes) {
            val key = keyOf(attribute) ?: return null
            if (!stamp.owns(key)) kept.add(attribute)
        }
        return kept
    }

    private fun keyOf(attribute: JsonObject): String? = when (val value = attribute["key"]) {
        null, JsonNull -> ""
        is JsonPrimitive -> if (value.isString) JsonScalars.str(value) else null
        is JsonArray, is JsonObject -> null
    }
}

private const val RESOURCE_KEY = "resource"
private const val ATTRIBUTES = "attributes"

private val DEFAULT_IDENTITY_NAMES = OtlpIdentityAttributes().let { setOf(it.person, it.email, it.team) }
