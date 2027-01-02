// NEW: Jan 2, 2027. One catalog: every extension this daemon has, as `GET /api/mods` lists them. A TypeScript mod was
// listed there, a mode under `GET /api/modes`, a project's archives nowhere, and a capability only in `splice status`.
// This adds the other kinds after the TypeScript mods, each with how it runs and where it is declared
// (splice.mods.ExtensionEntry). It changes nothing about how any of them loads or runs, and `GET /api/modes` answers
// as before: a mode's entry here is that route's row with the shared fields added.
package splice.modeshost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.capability.Capability
import splice.core.capability.CapabilityWorker
import splice.modes.api.FoundMode
import splice.mods.ExtensionDeclared
import splice.mods.ExtensionEntry
import splice.mods.ExtensionKind
import splice.mods.ExtensionPlace
import splice.mods.ExtensionRuntime
import java.nio.file.Path

private const val MODS_FIELD = "mods"
private const val PROJECT_FIELD = "project"
private const val CONFIG_FILE = "splice.toml"

/** What the booted splice.toml declares of extensions beside the modes' switches: its capability tables that are
 *  well-formed, in file order, and the [file] itself, null where the daemon booted without one. */
public data class DeclaredExtensions(public val file: Path?, public val capabilities: List<Capability>)

/** The kinds of extension the TypeScript mods' own catalog does not hold: the modes this daemon carries, the archives
 *  of the projects it serves now, and the capabilities splice.toml declared when it booted. */
public class ExtensionCatalog(private val modes: DaemonModes?, private val declared: DeclaredExtensions?) {
    private val config = declared?.file?.toString() ?: CONFIG_FILE

    /** [typescript], the TypeScript mods' answer, with every other extension listed after its own: modes by name, then
     *  the served projects' archives, then the capabilities in file order. Its other fields are kept. */
    public fun all(typescript: JsonObject): JsonObject {
        val listed = (typescript[MODS_FIELD] as? JsonArray).orEmpty()
        val others = modes?.let { carried(it) + ofProjects(it) }.orEmpty() + capabilities()
        return JsonObject(typescript + (MODS_FIELD to JsonArray(listed + others)))
    }

    private fun carried(held: DaemonModes): List<JsonObject> {
        val rows = ModeRows(held)
        return held.catalog.modes.sortedBy { it.name }.map { mode ->
            val (runtime, where) = source(held, mode)
            buildJsonObject {
                rows.row(mode).forEach { (key, value) -> put(key, value) }
                ExtensionEntry(ExtensionKind.MODE, mode.name, runtime, where).putInto(this)
            }
        }
    }

    /** How a mode of the daemon's own catalog runs and where it is declared: an archive `[[mods.jar]]` pins, one
     *  dropped into the mods folder, or splice.jar itself. */
    private fun source(held: DaemonModes, mode: FoundMode): Pair<ExtensionRuntime, ExtensionDeclared> {
        val pinned = held.pinnedArchive(mode)?.toString()
        val dropped = held.folder?.source(mode)?.toString()
        val place = when {
            pinned != null ->
                ExtensionDeclared(ExtensionPlace.SPLICE_TOML, "[[mods.jar]] in $config ($pinned)", pinned, "mods.jar")
            dropped != null -> ExtensionDeclared(ExtensionPlace.MODS_FOLDER, "$dropped (mods folder)", dropped)
            else -> ExtensionDeclared(ExtensionPlace.SPLICE_JAR, "splice.jar")
        }
        val archive = place.where != ExtensionPlace.SPLICE_JAR
        return (if (archive) ExtensionRuntime.JAR else ExtensionRuntime.BUILTIN) to place
    }

    /** The archives of each project served now, under the name that keeps a project's mode apart from the daemon's
     *  own and from another project's. */
    private fun ofProjects(held: DaemonModes): List<JsonObject> {
        val projects = held.projectModes ?: return emptyList()
        val rows = ModeRows(held)
        return projects.served().sortedBy { (root, mode) -> "${mode.name} $root" }.map { (root, mode) ->
            val folder = root.toString()
            val archive = projects.source(root, mode)?.toString()
            val text = "${archive ?: folder} (project $folder)"
            val where = ExtensionDeclared(ExtensionPlace.PROJECT, text, archive, project = folder)
            val entry = ExtensionEntry(ExtensionKind.MODE, projects.store(root, mode), ExtensionRuntime.JAR, where)
            buildJsonObject {
                rows.row(mode).forEach { (key, value) -> put(key, value) }
                put(PROJECT_FIELD, folder)
                entry.putInto(this)
            }
        }
    }

    private fun capabilities(): List<JsonObject> = declared?.capabilities.orEmpty().map { capability ->
        val table = "capabilities.${capability.name}"
        val file = declared?.file?.toString()
        val where = ExtensionDeclared(ExtensionPlace.SPLICE_TOML, "[$table] in $config", file, table)
        val worker = capability.work.worker
        buildJsonObject {
            put("name", capability.name)
            put("enabled", capability.heads.isNotEmpty())
            putJsonArray("heads") { capability.heads.forEach { add(it) } }
            put("call", capability.call.caller.wire)
            capability.call.tool?.let { put("tool", it.name) }
            put("place", capability.result.place.wire)
            put("may", capability.result.may.wire)
            put("timeout_s", capability.limits.timeoutS)
            put("on_failure", capability.limits.onFailure.wire)
            putJsonObject("worker") { worker(this, worker) }
            ExtensionEntry(ExtensionKind.CAPABILITY, capability.name, runtime(worker), where).putInto(this)
        }
    }

    private fun runtime(worker: CapabilityWorker): ExtensionRuntime = when (worker) {
        is CapabilityWorker.Http -> ExtensionRuntime.HTTP
        is CapabilityWorker.Mcp -> ExtensionRuntime.MCP
        is CapabilityWorker.Builtin -> ExtensionRuntime.BUILTIN
    }

    /** The worker as a mode's hook names its own (ModeRows): its kind, and where it is. */
    private fun worker(out: JsonObjectBuilder, worker: CapabilityWorker) = with(out) {
        when (worker) {
            is CapabilityWorker.Http -> {
                put("kind", "http")
                put("url", worker.url)
            }
            is CapabilityWorker.Mcp -> {
                put("kind", "mcp")
                put("server", worker.server)
                put("tool", worker.tool)
            }
            is CapabilityWorker.Builtin -> {
                put("kind", "builtin")
                put("name", worker.name)
            }
        }
    }
}
