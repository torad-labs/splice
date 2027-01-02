// NEW: Jan 2, 2027. What the running mods use and were not granted, each with the command that grants it. The words are
// the daemon's own, from the catalog `splice mod list` and the console read.
package splice.diagnostics.doctor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.EnvReader
import splice.core.util.JsonScalars

internal const val MODS_ROUTE = "/api/mods"
internal const val MODS_SECTION = "mods"

internal class DoctorModChecks {
    /** The catalog's entries in [body]. */
    fun read(body: String): DaemonRead<List<JsonObject>> =
        (JsonScalars.strictObjectOrNull(Json, body)?.get("mods") as? JsonArray)
            ?.let { DaemonRead.Answered(it.filterIsInstance<JsonObject>()) } ?: DaemonRead.Unreadable

    /** A row for each capability a mod lacks; none when nothing is missing or no daemon answers to ask. */
    fun checks(daemon: DaemonSnapshot, reads: DaemonReads, port: Int, env: EnvReader): List<DoctorCheck> {
        val read = if (daemon.unanswered == null) reads.mods(port, env) else null
        return (read as? DaemonRead.Answered)?.value.orEmpty().flatMap { mod ->
            (mod["missing"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { missing ->
                DoctorCheck(
                    "mod:${JsonScalars.str(mod, "name").orEmpty()}:${JsonScalars.str(missing, "capability").orEmpty()}",
                    CheckStatus.WARN,
                    JsonScalars.str(missing, "text").orEmpty(),
                    JsonScalars.str(missing, "command"),
                    fixKind = FixKind.COMMAND,
                )
            }
        }
    }
}
