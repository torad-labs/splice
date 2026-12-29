package splice.desktop.steer

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.storage.io.FileStateFile
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal const val PROJECT_STOPPING = "stopping"

/** The signed native control is separate from a steer or a window action. Ordinary Cowork has no space ID. */
@Serializable
public data class ProjectControl(
    val action: String,
    val chat: ProjectAddress,
    val id: String = "",
    val turn: String? = null,
    val version: Long = 0,
    val signature: String = "",
) {
    internal fun fields(): List<String> = listOf(
        "splice-project-control/v1", action, chat.space, chat.target, chat.session, id,
        turn.orEmpty(), version.toString(), "", "",
    )

    internal fun valid(verifier: SignedSteerVerifier): Boolean {
        if (version != 0L || !verifier.isValidId(chat.session)) return false
        return (chat.space.isEmpty() || verifier.isValidId(chat.space)) && validAction(verifier)
    }

    private fun validAction(verifier: SignedSteerVerifier): Boolean =
        when (action) {
            "status" -> id.isEmpty() && turn == null
            "stop" -> verifier.isValidId(id) && !turn.isNullOrBlank()
            else -> false
        }
}

@Serializable
public data class ProjectStop(val id: String, val turn: String, val status: String, val requestedAt: Long) {
    internal fun matches(request: ProjectControl): Boolean = id == request.id && turn == request.turn
    internal fun pending(nativeTurn: String): Boolean = turn == nativeTurn && status == PROJECT_STOPPING
}

@Serializable
public data class ProjectControlStatus(
    val status: String,
    val turn: String? = null,
    val stop: ProjectStop? = null,
) : ProjectResult()

@Serializable
private data class StopRecord(val command: ProjectControl, val stop: ProjectStop) {
    fun report(now: Long): ProjectStop {
        val stale = stop.status == PROJECT_STOPPING && now - stop.requestedAt >= RECEIPT_WAIT_MS
        return if (stale) stop.copy(status = "unknown") else stop
    }
}

/** The last Stop per chat survives daemon handover. It never launches a session or sends a prompt. */
internal class ProjectControls(
    directory: Path,
    private val paths: SignedSteerPaths,
    private val verifier: SignedSteerVerifier,
    private val clock: WallClock,
) {
    private val projects = DesktopProjectChatLiveness()
    private val store = FileStateFile(directory.resolve("stops.json"), ListSerializer(StopRecord.serializer()))
    private val localId = Regex("local_[a-fA-F0-9-]{36}")

    private fun file(chat: ProjectAddress): Path? {
        if (!localId.matches(chat.target)) return null
        val file = paths.projectFile(chat.target) ?: return null
        return if (chat.space.isNotEmpty()) {
            file.takeIf { projects.matchesProject(it, chat.space, chat.session) }
        } else {
            file.takeIf { cowork(it, chat) }
        }
    }

    /** A missing space in a signed request must never bypass the Project or parent archive check. */
    private fun cowork(file: Path, chat: ProjectAddress): Boolean {
        val row = JsonScalars.strictObjectOrNull(Json, Files.readString(file)) ?: return false
        if (row["sessionId"] != JsonPrimitive(chat.target)) return false
        if (row["cliSessionId"] != JsonPrimitive(chat.session)) return false
        if (row["hostLoopMode"] != JsonPrimitive(true) || row["isArchived"] == JsonPrimitive(true)) return false
        return listOf("spaceId", "mainChatSessionId", "archivedAt").all { JsonScalars.str(row[it]) == null }
    }

    fun apply(request: ProjectControl, poll: ProjectPoll?): ProjectResult {
        if (!request.valid(verifier)) return ProjectResult.Invalid
        if (request.action == "stop" && !verified(request)) return ProjectResult.Unsigned
        val chat = request.chat
        val file = file(chat) ?: return ProjectResult.Absent
        val turn = poll?.takeIf { it.controls && it.owns(file, chat.session) }?.turn
        if (request.action == "status") {
            val matching = current(chat.session)?.takeIf { it.command.chat == chat }
            return ProjectControlStatus("status", turn, matching?.report(clock()))
        }
        return stop(request, turn)
    }

    private fun stop(request: ProjectControl, turn: String?): ProjectControlStatus {
        val chat = request.chat
        SecureFile.ownerOnlyDirectory(store.path.parent)?.let { throw IOException("Desktop Stop privacy: $it") }
        return TopologyFileLock.held(store.path) {
            val rows = store.read().orEmpty()
            val last = rows.singleOrNull { it.command.chat == chat }?.report(clock())
            when {
                last?.matches(request) == true -> ProjectControlStatus(last.status, turn, last)
                last?.id == request.id -> ProjectControlStatus("conflict", turn, last)
                last?.status == "stopped" && last.turn == request.turn ->
                    ProjectControlStatus("already_over", turn, last)
                turn == null -> ProjectControlStatus("not_listening", stop = last)
                turn != request.turn -> ProjectControlStatus("already_over", turn, last)
                else -> {
                    val stop = ProjectStop(request.id, turn, PROJECT_STOPPING, clock())
                    store.write(rows.filterNot { it.command.chat.session == chat.session } + StopRecord(request, stop))
                    ProjectControlStatus(PROJECT_STOPPING, turn, stop)
                }
            }
        }
    }

    /** Re-offer only to that exact live native turn, including if the first HTTP response was lost. */
    fun interrupt(session: String, poll: ProjectPoll): ProjectStop? {
        if (!poll.controls) return null
        val row = current(session) ?: return null
        val stop = row.report(clock())
        if (!stop.pending(poll.turn)) return null
        if (!verified(row.command)) return null
        return file(row.command.chat)?.let { path -> stop.takeIf { poll.owns(path, session) } }
    }

    fun finish(poll: ProjectPoll, event: ProjectHook) {
        val result = when (event.event) {
            "abort" -> "stopped"
            "finish" -> "already_over"
            "stop_failed" -> "failed"
            else -> return
        }
        val row = current(event.session) ?: return
        if (!row.stop.pending(event.turn)) return
        val file = file(row.command.chat) ?: return
        if (poll.owns(file, event.session)) settle(row, result)
    }

    private fun settle(row: StopRecord, result: String) = TopologyFileLock.held(store.path) {
        val rows = store.read().orEmpty()
        if (row in rows) {
            val settled = row.copy(stop = row.stop.copy(status = result))
            store.write(rows.map { if (it == row) settled else it })
        }
    }

    private fun current(session: String): StopRecord? =
        store.read()?.singleOrNull { it.command.chat.session == session }

    private fun verified(request: ProjectControl): Boolean = verifier.verifyFields(request.fields(), request.signature)
}
