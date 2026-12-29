// NEW: Oct 10, 2026 — the record of every session splice has seen, kept past Claude Code's own registration.
//
// WHY A RECORD OF OUR OWN. Claude Code deletes a session's registration once its process is gone (a real machine
// held 33 registrations and not one dead pid, Oct 10), so a listing read only from those files has no ended
// sessions: Sessions' Ended fold stays empty and Requests cannot name the session a row came from. This keeps
// what a card needs to name one, and nothing else: its id, name, folder, head (or door) and last activity. Never a
// word of its transcript.
//
// IT IS HISTORY. One file per session, written with its last activity as the file's own time, so the one history
// window ages it like every other store (HistoryWiring through KeptHistoryStores): a read leaves out what the
// window no longer keeps, and the save that shortens the window deletes it in the same cut.
package splice.sessions.registry

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.memory.HeapCategory
import splice.core.memory.HeapOwnerState
import splice.core.memory.HeapOwners
import splice.core.memory.HeapReservations
import splice.core.perf.KeptHistory
import splice.core.topology.LaunchDoor
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** The folder under the state directory the record lives in, which Your data counts as [SEEN_SESSIONS_KEY]. */
public const val SEEN_SESSIONS_DIR: String = "sessions-seen"

/** The key Your data names this store by, in a history read's held stores. */
public const val SEEN_SESSIONS_KEY: String = "session_record"

// why: a session id is a file name here, so only the shape Claude Code writes is ever one; anything else could
// name a path outside the record.
private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,128}")

// why: a record is five short fields; anything larger is not one of ours and is not read.
private const val MAX_SEEN_BYTES = 8L shl 10

// why: 32 estimates fixed overhead for an escaped list; its records have separate ownership tickets.
private const val SEEN_LIST_BYTES = 32L

// The door a gone door session ran on, kept in place of a head.
private const val DOOR_COMMAND = "door_command"
private const val DOOR_ADDRESS = "door_address"
private const val DOOR_MACHINE = "door_machine"

// why: budget 8 bytes per list reference to allow full-width JVM references.
private const val SEEN_LIST_REFERENCE_BYTES = 8L

/** What the record keeps of one session. */
internal data class SeenSession(
    val sessionId: String,
    val name: String?,
    val cwd: String?,
    val head: String?,
    val lastActivityMs: Long,
    /** The door a session no head was its own ran on (door-sessions): a gone door session read "unknown head" without
     *  it (Dec 20, 2026). */
    val door: LaunchDoor? = null,
)

/** Every session splice has listed, kept by its last activity under the history window [kept] reads now. */
public class SeenSessions(
    private val dir: Path,
    private val kept: KeptHistory,
    private val heap: HeapReservations? = null,
    private val clock: WallClock = WallClock { System.currentTimeMillis() },
) {
    private val json = SpliceJson.ignoreUnknown

    // Bounded metadata and ended projections, by session id. Only this class writes the files and the history
    // window deletes them. A listing reads the folder once and reuses held facts; eviction rereads a record rather
    // than dropping it from the result. A listing also writes only what changed against those facts.
    private val held = SeenSessionCache(heap)

    /** Records [records] that name a session, writing a file only when what it keeps changed. A record that cannot
     *  be written is skipped: the listing it came from is still served whole. */
    @Synchronized
    internal fun note(records: List<SessionRecord>) {
        latest(records).forEach { seen ->
            if (held[seen.sessionId] == seen) return@forEach
            Cancellables.runCatchingCancellable { write(seen) }
                .onSuccess { held[seen.sessionId] = seen }
                .onFailure { HandledFailures.record("seen_sessions.write", it) }
        }
    }

    /** The head recorded for [sessionId], or null when none is, the file is gone or the window no longer keeps it. */
    internal fun headOf(sessionId: String): String? {
        if (!SESSION_ID.matches(sessionId)) return null
        val cutoff = kept.now().cutoffMs(clock()) ?: Long.MIN_VALUE
        val file = dir.resolve("$sessionId.json")
        // one stat: a held record whose file Your data deleted names no head
        return (held[sessionId]?.takeIf { Files.exists(file) } ?: recorded(sessionId))
            ?.takeIf { it.lastActivityMs >= cutoff }?.head
    }

    /** The sessions recorded that [present] does not hold and the window still keeps, newest first. */
    internal fun absent(present: Set<String>): List<SeenSession> {
        val cutoff = kept.now().cutoffMs(clock()) ?: Long.MIN_VALUE
        val files = files()
        held.retain(files.mapTo(HashSet()) { it.fileName.toString().removeSuffix(".json") })
        val records = files.asSequence()
            .map { it.fileName.toString().removeSuffix(".json") }
            .filter { it !in present && SESSION_ID.matches(it) }
            .mapNotNull { held[it] ?: recorded(it) }
            .filter { it.lastActivityMs >= cutoff }
            .sortedByDescending { it.lastActivityMs }
            .toList()
        if (records.isNotEmpty()) {
            heap?.let {
                // The records own separate tickets. This estimates only the escaped list and its references.
                HeapOwners.observe(
                    records,
                    it,
                    SEEN_LIST_BYTES + SEEN_LIST_REFERENCE_BYTES * records.size,
                    HeapCategory.TRANSCRIPT_CACHE,
                    HeapOwnerState.AWAITING_COLLECTION,
                )
            }
        }
        return records
    }

    /** Reuses the ended projection while its recorded facts are unchanged. */
    internal fun ended(record: SeenSession): SessionRecord = held.ended(record)

    /** What is kept of each session [records] name. Two processes can be registered for one session: the older one's
     *  facts are taken first, so the newer one's stand. */
    private fun latest(records: List<SessionRecord>): Collection<SeenSession> {
        val sessions = LinkedHashMap<String, SeenSession>()
        records.mapNotNull { record -> activity(record)?.let { it to record } }
            .sortedBy { (at, _) -> at }
            .forEach { (at, record) ->
                val id = record.sessionId?.takeIf(SESSION_ID::matches) ?: return@forEach
                sessions[id] = seen(id, record, at, sessions[id] ?: held[id] ?: recorded(id))
            }
        return sessions.values
    }

    /** When [record]'s session was last active, or null when its registration names no time. */
    private fun activity(record: SessionRecord): Long? =
        listOfNotNull(record.process.updatedAt, record.status.updatedAt, record.process.startedAt).maxOrNull()

    private fun seen(id: String, record: SessionRecord, at: Long, earlier: SeenSession?): SeenSession {
        val (head, door) = place(record, earlier)
        return SeenSession(
            sessionId = id,
            name = record.name ?: earlier?.name,
            cwd = record.process.cwd ?: earlier?.cwd,
            head = head,
            lastActivityMs = maxOf(at, earlier?.lastActivityMs ?: at),
            door = door,
        )
    }

    /** Where [record] runs, its head or its door and never both: a session resumed on a door left the head it was on,
     *  and the reverse. A record that names neither keeps what [earlier] named. */
    private fun place(record: SessionRecord, earlier: SeenSession?): Pair<String?, LaunchDoor?> =
        when (val route = record.route) {
            is SessionRoute.Head -> route.key to null
            is SessionRoute.Door -> null to route.door
            SessionRoute.Direct, SessionRoute.Unknown -> earlier?.head to earlier?.door
        }

    private fun write(seen: SeenSession) {
        val file = dir.resolve("${seen.sessionId}.json")
        val body = buildJsonObject {
            put("session_id", seen.sessionId)
            seen.name?.let { put("name", it) }
            seen.cwd?.let { put("cwd", it) }
            seen.head?.let { put("head", it) }
            seen.door?.let { door ->
                put(DOOR_COMMAND, door.command)
                put(DOOR_ADDRESS, door.address)
                door.machine?.let { put(DOOR_MACHINE, it) }
            }
            put("last_activity_ms", seen.lastActivityMs)
        }
        SecureFile.writeAtomic0600(file, body.toString())
        // The file's own time is its last activity, which is what the history window ages it by.
        Files.setLastModifiedTime(file, FileTime.fromMillis(seen.lastActivityMs))
    }

    /** [sessionId]'s record read from its file, and held for the next listing. A file that holds another session's
     *  record is none of its own. */
    private fun recorded(sessionId: String): SeenSession? =
        read(dir.resolve("$sessionId.json"))?.takeIf { it.sessionId == sessionId }?.also { held[sessionId] = it }

    private fun read(file: Path): SeenSession? {
        val obj = text(file)?.let { JsonScalars.objectOrNull(json, it) } ?: return null
        val id = JsonScalars.str(obj, "session_id")?.takeIf(SESSION_ID::matches)
        val at = JsonScalars.long(obj, "last_activity_ms")
        return if (id == null || at == null) {
            null
        } else {
            SeenSession(
                id,
                JsonScalars.str(obj, "name"),
                JsonScalars.str(obj, "cwd"),
                JsonScalars.str(obj, "head"),
                at,
                door(obj),
            )
        }
    }

    /** The door [obj] keeps, or null when it keeps none. */
    private fun door(obj: JsonObject): LaunchDoor? {
        val command = JsonScalars.str(obj, DOOR_COMMAND) ?: return null
        val address = JsonScalars.str(obj, DOOR_ADDRESS) ?: return null
        return LaunchDoor(command, address, JsonScalars.str(obj, DOOR_MACHINE))
    }

    /** A record file's text, or null when it is missing, unreadable or larger than any record. */
    private fun text(file: Path): String? {
        if (!Files.exists(file)) return null
        return try {
            if (Files.size(file) > MAX_SEEN_BYTES) null else PathProbe.text(file)
        } catch (failure: IOException) {
            HandledFailures.record("seen_sessions.read", failure)
            null
        }
    }

    private fun files(): List<Path> {
        if (!Files.exists(dir)) return emptyList()
        return try {
            Files.newDirectoryStream(dir, "*.json").use { stream ->
                stream.filterNot { it.fileName.toString().startsWith(".") }
            }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("seen_sessions.list_dir", failure)
            emptyList()
        } catch (failure: IOException) {
            HandledFailures.record("seen_sessions.list_dir", failure)
            emptyList()
        }
    }
}
