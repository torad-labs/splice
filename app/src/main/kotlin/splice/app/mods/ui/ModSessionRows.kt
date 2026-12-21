package splice.app.mods.ui

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.ModPorts
import splice.app.control.mount.ControlReplies
import splice.core.util.JsonScalars
import splice.mods.events.ModEventText
import splice.mods.install.ModRefusal
import splice.mods.run.ModRunner
import splice.mods.sessions.HeadlessSessionRows
import splice.mods.ui.CONSOLE
import splice.mods.ui.ModApp
import splice.mods.ui.ModRowNotices
import splice.mods.ui.ModRowReader
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionListing

/** One normalized read. Mods see only their own host projection via next(e), never another mod's rows. */
internal class ModSessionRows(private val ports: ModPorts) {
    private val rows = linkedMapOf<String, JsonObject>()
    private val issues = mutableMapOf<String, MutableList<String>>()

    suspend fun answer(call: ApplicationCall, owner: Boolean) {
        val runner = ports.modRunner ?: return ControlReplies.unavailable(call, "no mod runner")
        val surface = call.request.queryParameters["surface"] ?: CONSOLE
        // Sample before asking: an invalidation during a read must still cause a refresh.
        val revision = runner.revision
        runner.hostRows().filterIsInstance<JsonObject>().forEach(::add)
        addHeadless()
        if (owner || surface == CONSOLE) {
            contributions(runner, surface)
            hierarchy()
            ModRowNotices.publish(call, revision, issues)
        }
        val body = buildJsonObject {
            put("rows", JsonArray(rows.values.toList()))
            put("revision", revision)
        }
        ControlReplies.respond(call, body.toString())
    }

    /** A launch without a registration can predate the first installed mod and its session ledger. */
    private fun addHeadless() {
        val scrubber = ModEventText()
        for (record in SessionListing(HeadlessSessionRows { ports.modLaunches }.rows()).bySession()) {
            val id = record.sessionId?.takeIf { ':' !in it && scrubber.safe(it) }
            if (id == null || id in rows) continue
            rows[id] = buildJsonObject {
                put("id", id)
                put("kind", "session")
                put("title", id)
                put("status", if (record.availability == SessionAvailability.GONE) "done" else "working")
                put("labels", scrubber.labels(record.client.launchLabels.orEmpty()))
            }
        }
    }

    private suspend fun contributions(runner: ModRunner, surface: String) = coroutineScope {
        val apps = runner.surfaces().map(::ModApp).filter { it.listsRows && it.serves(surface) }
        val reads = apps.map { app -> async { read(app, surface) } }
        for ((app, result) in apps.zip(reads.awaitAll())) {
            val problems = mutableListOf<String>()
            result.onSuccess { ModRowReader(app).read(it, problems).forEach(::add) }
                .onFailure { problems.add(it.message.orEmpty()) }
            if (problems.isNotEmpty()) issues[app.name] = problems
        }
    }

    private suspend fun read(app: ModApp, surface: String): Result<JsonArray> = try {
        Result.success(app.rows(surface))
    } catch (refused: ModRefusal) {
        Result.failure(refused)
    }

    private fun add(row: JsonObject) {
        rows.putIfAbsent(JsonScalars.strIfString(row["id"]), row)
    }

    /** Resolve after the complete merge: parents can follow children. Visit each edge once, without recursion. */
    private fun hierarchy() {
        val pending = rows.filterValues { "parent" in it }.keys.toMutableSet()
        val path = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            path.clear()
            resolvePath(pending, path)
        }
    }

    private fun resolvePath(pending: MutableSet<String>, path: MutableSet<String>) {
        var id = pending.first()
        while (pending.remove(id)) {
            path.add(id)
            val row = rows.getValue(id)
            val parent = JsonScalars.strIfString(row["parent"])
            if (parent !in rows || parent in path) {
                val mod = JsonScalars.strIfString(row["mod"])
                val why = if (parent in path) "forms a cycle" else "was not found"
                notice(mod, "Mod $mod: row $id's parent $parent $why")
                rows[id] = JsonObject(row - "parent")
                break
            }
            id = parent
        }
    }

    private fun notice(mod: String, message: String) {
        issues.getOrPut(mod) { mutableListOf() }.add(message)
    }
}
