package splice.mods.run

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.launch.LaunchModSettings
import splice.mods.events.ModEventText
import splice.mods.install.ModProject
import splice.mods.sessions.ModLaunches
import splice.mods.sessions.ModLiveSession
import splice.mods.sessions.ModSessionTracker
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource

public interface ModSessions {
    /** Only the host itself has no Mod audience; every Bun call supplies the connected Mod's name. */
    public fun list(mod: String?): JsonArray
}

public class ModCallRows(
    private val sessions: SessionSource,
    private val launches: ModLaunches,
    private val text: ModEventText = ModEventText(),
    private val tracked: ModSessionTracker? = null,
) : ModSessions {
    override fun list(mod: String?): JsonArray {
        val listing = sessions.list()
        if (listing.error != null) throw java.io.IOException("could not read the session registry")
        val scrubber = text.snapshot()
        val active = tracked?.active().orEmpty()
        val registered = listing.bySession()
        val registeredIds = registered.mapNotNull(SessionRecord::sessionId).toHashSet()
        val headless = active.mapNotNull { (id, row) ->
            val hidden = mod != null && row.off?.suppresses(mod) == true
            if (id in registeredIds || hidden) null else headless(id, row, scrubber)
        }
        return JsonArray(registered.mapNotNull { row(it, mod, active, scrubber) } + headless)
    }

    private fun headless(id: String, session: ModLiveSession, scrubber: ModEventText): JsonObject? =
        id.takeIf { ':' !in it && scrubber.safe(it) }?.let { row(id, id, "working", scrubber.labels(session.labels)) }

    private fun row(
        record: SessionRecord,
        mod: String?,
        active: Map<String, ModLiveSession>,
        scrubber: ModEventText,
    ): JsonObject? {
        val id = record.sessionId?.takeIf { ':' !in it && scrubber.safe(it) } ?: return null
        val live = active[id]
        val settings = if (live == null) settings(record, id) else null
        if (mod != null && optedOut(mod, id, live, settings)) return null
        val labels = live?.labels?.let(scrubber::labels) ?: settings?.labels?.let { scrubber.labels(it) }
        val needs = if (mod == null) record.status.waitingFor?.let(scrubber::text) else null
        return row(id, title(record, id, scrubber), status(record), labels, needs)
    }

    private fun optedOut(mod: String, id: String, live: ModLiveSession?, settings: LaunchModSettings?): Boolean {
        val off = when {
            live != null -> live.off
            settings != null -> settings.modsOff
            else -> launches.forSession(id)?.settings?.modsOff
        }
        return off?.suppresses(mod) == true
    }

    private fun title(record: SessionRecord, id: String, scrubber: ModEventText): String =
        record.name?.takeIf { it.isNotBlank() && scrubber.safe(it) } ?: id

    private fun settings(record: SessionRecord, id: String): LaunchModSettings? {
        val pid = record.process.pid.takeUnless { record.availability == SessionAvailability.GONE }
        return launches.forRecord(id, pid)?.settings
    }

    private fun row(
        id: String,
        title: String,
        status: String,
        labels: JsonObject?,
        needs: String? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", "session")
        put("title", title)
        put("status", status)
        if (labels != null) put("labels", labels)
        if (needs != null) put("needs", buildJsonObject { put("text", needs) })
    }

    private fun status(record: SessionRecord): String = when {
        record.availability == SessionAvailability.GONE -> "done"
        record.availability == SessionAvailability.STALE -> "paused"
        record.status.state == "failed" -> "failed"
        record.status.waitingFor != null || record.status.state == "waiting" -> "waiting"
        record.status.state in setOf("working", "busy") -> "working"
        else -> "paused"
    }
}

internal class ModCalls {
    @Volatile
    public var sessions: ModSessions? = null

    public fun hostRows(): JsonArray = sessions?.list(null) ?: JsonArray(emptyList())

    /** A project package lists only its own project's sessions. */
    public fun reply(mod: String, project: ModProject?, id: Long, method: String?): JsonObject {
        if (method != "sessions.list") return error(id, "This mod host request is not served.")
        val source = sessions ?: return error(id, "The session registry is not available.")
        val listed = source.list(mod)
        val rows = if (project == null) {
            listed
        } else {
            JsonArray(listed.filter { project.admits(JsonScalars.strIfString((it as? JsonObject)?.get("id"))) })
        }
        return buildJsonObject {
            put("type", "reply")
            put("id", id)
            put("rows", rows)
        }
    }

    public fun error(id: Long, message: String): JsonObject = buildJsonObject {
        put("type", "reply")
        put("id", id)
        put("error", message)
    }
}
