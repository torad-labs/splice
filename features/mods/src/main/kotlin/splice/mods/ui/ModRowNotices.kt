package splice.mods.ui

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** The catalog can explain flattened hierarchies without running any handlers, even on an individual mod read. */
public object ModRowNotices {
    private data class Snapshot(val revision: Long, val errors: Map<String, String>)

    private val key = AttributeKey<Snapshot>("splice.mod-row-notices")

    public fun publish(call: ApplicationCall, revision: Long, errors: Map<String, List<String>>) {
        val messages = errors.mapValues { (_, problems) -> problems.joinToString("\n") }
        call.application.attributes.put(key, Snapshot(revision, messages))
    }

    public fun catalog(call: ApplicationCall, revision: Long?, body: JsonObject): JsonObject {
        val snapshot = call.application.attributes.getOrNull(key) ?: return body
        if (snapshot.revision != revision || snapshot.errors.isEmpty()) return body
        val mods = body["mods"] as? JsonArray
        return if (mods == null) {
            annotate(body, snapshot)
        } else {
            val rows = mods.map { if (it is JsonObject) annotate(it, snapshot) else it }
            JsonObject(body + ("mods" to JsonArray(rows)))
        }
    }

    private fun annotate(row: JsonObject, snapshot: Snapshot): JsonObject {
        val issue = snapshot.errors[JsonScalars.strIfString(row["name"])] ?: return row
        val detail = listOfNotNull(JsonScalars.str(row, "lastError"), issue).joinToString("\n")
        return JsonObject(row + ("lastError" to JsonPrimitive(detail)))
    }
}
