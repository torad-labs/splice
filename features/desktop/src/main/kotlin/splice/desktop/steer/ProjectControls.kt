package splice.desktop.steer

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.desktop.DoorAsk
import splice.desktop.DoorRoute
import splice.desktop.catalog.DoorCatalog
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.storage.io.FileStateFile
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Project controls never submit a prompt, wake a chat or change the profile's default. */
internal class ProjectControls(
    directory: Path,
    private val paths: SignedSteerPaths,
    private val verifier: SignedSteerVerifier,
    private val clock: WallClock,
) {
    private val chats = DesktopProjectChatLiveness()
    private val store = FileStateFile(
        directory.resolve("controls.json"),
        ListSerializer(ProjectControlState.serializer()),
    )
    private val pending = ConcurrentHashMap<String, FirstStep>()

    private data class FirstStep(
        val chat: ProjectAddress,
        val version: Long,
        val turn: String,
        val owner: ProcessHandle,
    )

    private fun file(chat: ProjectAddress): Path? = paths.projectFile(chat.target)?.takeIf {
        chats.matchesProject(it, chat.space, chat.session)
    }

    fun apply(request: ProjectControl, poll: ProjectPoll?, catalog: DoorCatalog?): ProjectResult {
        if (!request.valid(verifier)) return ProjectResult.Invalid
        if (request.action != "status" && !verifier.verifyFields(request.fields(), request.signature)) {
            return ProjectResult.Unsigned
        }
        val chat = request.chat
        val file = file(chat) ?: return ProjectResult.Absent
        val turn = poll?.takeIf { it.controls && it.owns(file, chat.session) }?.turn
        if (request.action == "status") {
            val row = store.read()?.singleOrNull { it.chat == chat } ?: ProjectControlState(chat)
            return row.copy(stop = row.stop?.report(clock())).receipt(turn, "status")
        }
        return edit(chat) { row ->
            if (request.action == "stop") stop(row, request, turn) else choose(row, request, catalog)
        }.receipt(turn, clock())
    }

    private class Change(val state: ProjectControlState, val status: String) {
        fun receipt(turn: String?, now: Long): ProjectControlStatus =
            state.copy(stop = state.stop?.report(now)).receipt(turn, status)
    }

    private fun choose(row: ProjectControlState, request: ProjectControl, catalog: DoorCatalog?): Change = when {
        row.choice == request -> Change(row, "saved")
        row.version != request.version || row.choice?.id == request.id -> Change(row, "changed")
        request.model != null && !request.offered(requireNotNull(catalog)) -> Change(row, "unavailable")
        else -> Change(row.copy(version = row.version + 1, choice = request, observed = null), "saved")
    }

    private fun stop(row: ProjectControlState, request: ProjectControl, turn: String?): Change {
        val last = row.stop?.report(clock())
        return when {
            last?.id == request.id && last.turn == request.turn -> Change(row, last.status)
            last?.turn == request.turn && last?.status == "stopped" -> Change(row, "already_over")
            turn == null -> Change(row, "not_listening")
            turn != request.turn -> Change(row, "already_over")
            else -> Change(row.copy(stop = ProjectStop(request.id, turn, PROJECT_STOPPING, clock())), PROJECT_STOPPING)
        }
    }

    /** A retry can interrupt only this same turn. Even a delayed HTTP response faces the CLI's turn-id check. */
    fun interrupt(session: String, poll: ProjectPoll): ProjectStop? {
        if (!poll.controls) return null
        val row = state(session) ?: return null
        val stop = row.stop?.report(clock()) ?: return null
        if (stop.turn != poll.turn || stop.status != PROJECT_STOPPING) return null
        return file(row.chat)?.let { path -> stop.takeIf { poll.owns(path, session) } }
    }

    fun hook(poll: ProjectPoll, event: ProjectHook): ProjectPick? {
        if (!poll.controls || event.event !in setOf("start", "finish", "abort", "stop_failed")) return null
        val row = state(event.session) ?: return null
        val owner = file(row.chat)?.let { poll.owner(it, event.session) } ?: return null
        if (event.event == "start") return start(row, event.turn, owner)
        ended(row, owner, event)
        return null
    }

    private fun ended(row: ProjectControlState, owner: ProcessHandle, event: ProjectHook) {
        val step = pending[event.session]
        if (step?.turn == event.turn && step.owner == owner) pending.remove(event.session, step)
        if (row.stop?.turn == event.turn) finish(row.chat, event)
    }

    private fun finish(chat: ProjectAddress, event: ProjectHook) {
        val result = when (event.event) {
            "abort" -> "stopped"
            "finish" -> "already_over"
            else -> "failed"
        }
        edit(chat) { row ->
            val stop = row.stop
            if (stop?.turn != event.turn || stop.status != PROJECT_STOPPING) return@edit Change(row, "unchanged")
            Change(row.copy(stop = stop.copy(status = result)), result)
        }
    }

    private fun start(row: ProjectControlState, turn: String, owner: ProcessHandle): ProjectPick? {
        val choice = row.choice ?: return null
        val pick = row.pick ?: return null
        if (!verifier.verifyFields(choice.fields(), choice.signature)) return null
        if (row.observed == null) pending[row.chat.session] = FirstStep(row.chat, row.version, turn, owner)
        return pick
    }

    /** Called only on the way to a provider, after the helper had first refusal. */
    fun routed(call: ApplicationCall, cli: String, ask: DoorAsk, route: DoorRoute, origin: ProjectOrigin) {
        val step = pending[cli] ?: return
        val file = file(step.chat) ?: return
        if (origin.owner(call, file, cli) != step.owner || !pending.remove(cli, step)) return
        val effort = JsonScalars.str(ask.request["output_config"] as? JsonObject, "effort")
        val observed = ProjectRun(step.turn, route.askedModel(ask), route.upstream, effort)
        edit(step.chat) { row ->
            if (row.version != step.version) return@edit Change(row, "changed")
            Change(row.copy(observed = observed), "observed")
        }
    }

    private fun state(session: String): ProjectControlState? = store.read()?.singleOrNull { it.chat.session == session }

    private inline fun edit(chat: ProjectAddress, update: (ProjectControlState) -> Change): Change {
        SecureFile.ownerOnlyDirectory(store.path.parent)?.let { throw IOException("Project controls privacy: $it") }
        return TopologyFileLock.held(store.path) {
            val rows = store.read().orEmpty()
            val old = rows.singleOrNull { it.chat == chat } ?: ProjectControlState(chat)
            val result = update(old)
            if (old != result.state) store.write(rows.filterNot { it.chat == chat } + result.state)
            result
        }
    }
}
