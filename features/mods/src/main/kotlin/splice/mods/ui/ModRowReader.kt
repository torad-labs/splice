package splice.mods.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.ControlFields.LABEL
import splice.launch.recipe.LaunchLabels
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

private const val MAX_ACTIONS = 4 // why: the app contract gives each row at most four buttons
private val statuses = setOf("working", "waiting", "paused", "done", "failed")
private val rowFields = setOf(
    "id", "kind", "mod", "parent", "title", "status", "progress", "needs", "labels", "actions",
)
private val actionFields = setOf(LABEL, "tool", "arguments", "confirm", "input")
private val inputFields = setOf("name", LABEL, "placeholder", "multiline")

/** next(e) returns the caller's private host projection. Host rows never come back through this trust boundary. */
public class ModRowReader(private val app: ModApp) {
    private val fields = ModUiReplies(app)

    public fun read(rows: JsonArray, issues: MutableList<String>): List<JsonObject> = rows.mapNotNull { value ->
        val row = value as? JsonObject
        if (row?.get("kind") == JsonPrimitive("session") && "mod" !in row) return@mapNotNull null
        val problem = problem(row)
        if (problem != null) {
            val id = JsonScalars.strIfString(row?.get("id")).ifBlank { "(unnamed)" }
            issues.add("Mod ${app.name}: row $id has invalid $problem")
            null
        } else {
            row
        }
    }

    public suspend fun contains(surface: String, id: String): Boolean =
        app.rows(surface).filterIsInstance<JsonObject>().any { it["id"] == JsonPrimitive(id) && problem(it) == null }

    private fun problem(row: JsonObject?): String? = when {
        row == null || !rowFields.containsAll(row.keys) -> "fields"
        row["mod"] != JsonPrimitive(app.name) -> "owner"
        !app.owns(JsonScalars.strIfString(row["id"])) -> "id"
        !modKind(row) -> "kind"
        !fields.string(row["title"]) -> "title"
        JsonScalars.strIfString(row["status"]) !in statuses -> "status"
        else -> row.keys.firstOrNull { !validField(row, it) }
    }

    private fun modKind(row: JsonObject): Boolean {
        val kind = JsonScalars.strIfString(row["kind"])
        return kind.isNotBlank() && kind != "session"
    }

    private fun validField(row: JsonObject, key: String): Boolean = when (key) {
        "parent" -> JsonScalars.strIfString(row[key]).isNotBlank()
        "progress" -> progress(row[key] as? JsonObject)
        "needs" -> needs(row[key] as? JsonObject)
        "labels" -> (row[key] as? JsonObject)?.let(LaunchLabels::validRow) == true
        "actions" -> actions(row[key] as? JsonArray)
        else -> true
    }

    private fun progress(value: JsonObject?): Boolean =
        value != null && fields.number(value["done"]) != null && fields.number(value["total"]) != null

    private fun needs(value: JsonObject?): Boolean {
        if (value == null || !fields.string(value["text"])) return false
        if ("deadline" !in value) return true
        return try {
            OffsetDateTime.parse(JsonScalars.strIfString(value["deadline"]))
            true
        } catch (failure: DateTimeParseException) {
            HandledFailures.record("mods.row.deadline", failure)
            false
        }
    }

    private fun actions(value: JsonArray?): Boolean =
        value != null && value.size <= MAX_ACTIONS && value.all { it is JsonObject && action(it) }

    private fun action(value: JsonObject): Boolean {
        if (!app.offers(JsonScalars.strIfString(value["tool"])) || !fields.string(value[LABEL])) return false
        return actionFields.containsAll(value.keys) && value.all { (key, field) ->
            when (key) {
                "arguments" -> field is JsonObject
                "confirm" -> fields.flag(field)
                "input" -> input(field as? JsonObject)
                else -> true
            }
        }
    }

    private fun input(value: JsonObject?): Boolean = when {
        value == null -> false
        JsonScalars.strIfString(value["name"]).isBlank() || !fields.string(value[LABEL]) -> false
        "placeholder" in value && !fields.string(value["placeholder"]) -> false
        "multiline" in value && !fields.flag(value["multiline"]) -> false
        else -> inputFields.containsAll(value.keys)
    }
}
