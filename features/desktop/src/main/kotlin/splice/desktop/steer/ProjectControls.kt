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

public fun interface GatewayTurnOwner {
    public operator fun invoke(session: String): Boolean
}

internal const val PROJECT_STOPPING = "stopping"
private const val ALREADY_OVER = "already_over"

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
    val gatewayTurn: String? = null,
) : ProjectResult()

@Serializable
private data class StopRecord(val command: ProjectControl, val stop: ProjectStop) {
    fun report(now: Long): ProjectStop {
        val stale = stop.status == PROJECT_STOPPING && now - stop.requestedAt >= RECEIPT_WAIT_MS
        return if (stale) stop.copy(status = "unknown") else stop
    }
}

/** Keep signed receipts across later turns and daemon handover. Never launch a session or send a prompt. */
internal class ProjectControls(
    directory: Path,
    private val paths: SignedSteerPaths,
    private val verifier: SignedSteerVerifier,
    private val clock: WallClock,
    private val gatewayOwns: GatewayTurnOwner,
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
        val turn = poll?.takeIf { it.controls && !gatewayOwns(chat.session) }
            ?.takeIf { it.owns(file, chat.session) }?.turn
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
            val prior = rows.lastOrNull { it.stop.id == request.id }
            if (prior != null) {
                val receipt = prior.report(clock())
                if (prior.command.chat != chat || !receipt.matches(request)) {
                    return@held ProjectControlStatus("conflict", turn)
                }
                return@held ProjectControlStatus(receipt.status, turn, receipt)
            }
            record(rows, request, turn)
        }
    }

    private fun record(rows: List<StopRecord>, request: ProjectControl, turn: String?): ProjectControlStatus {
        val last = rows.lastOrNull { it.command.chat == request.chat && it.stop.turn == request.turn }?.report(clock())
        // Multiple presses on one live turn share its deadline, even between native polls.
        val receipt = when (last?.status) {
            PROJECT_STOPPING -> last.copy(id = request.id)
            "stopped", ALREADY_OVER -> return ProjectControlStatus(ALREADY_OVER, turn, last)
            else -> {
                if (turn == null) return ProjectControlStatus("not_listening", stop = last)
                if (turn != request.turn) return ProjectControlStatus(ALREADY_OVER, turn, last)
                ProjectStop(request.id, turn, PROJECT_STOPPING, clock())
            }
        }
        store.write(rows + StopRecord(request, receipt))
        return ProjectControlStatus(PROJECT_STOPPING, turn, receipt)
    }

    /** Re-offer only to that exact live native turn, including if the first HTTP response was lost. */
    fun interrupt(session: String, poll: ProjectPoll): ProjectStop? {
        if (!poll.controls || gatewayOwns(session)) return null
        val row = current(session, poll.turn) ?: return null
        val stop = row.report(clock())
        if (!stop.pending(poll.turn)) return null
        if (!verified(row.command)) return null
        return file(row.command.chat)?.let { path -> stop.takeIf { poll.owns(path, session) } }
    }

    fun finish(poll: ProjectPoll, event: ProjectHook) {
        val result = when (event.event) {
            "abort" -> "stopped"
            "finish" -> ALREADY_OVER
            "stop_failed" -> "failed"
            else -> return
        }
        val row = current(event.session, event.turn) ?: return
        if (!row.stop.pending(event.turn)) return
        val file = file(row.command.chat) ?: return
        if (poll.owns(file, event.session)) settle(row, result)
    }

    private fun settle(row: StopRecord, result: String) = TopologyFileLock.held(store.path) {
        val rows = store.read().orEmpty()
        val updated = rows.map {
            if (it.command.chat == row.command.chat && it.stop.pending(row.stop.turn)) {
                it.copy(stop = it.stop.copy(status = result))
            } else {
                it
            }
        }
        if (updated != rows) store.write(updated)
    }

    private fun current(session: String, turn: String? = null): StopRecord? =
        store.read()?.lastOrNull { it.command.chat.session == session && (turn == null || it.stop.turn == turn) }

    private fun verified(request: ProjectControl): Boolean = verifier.verifyFields(request.fields(), request.signature)
}
