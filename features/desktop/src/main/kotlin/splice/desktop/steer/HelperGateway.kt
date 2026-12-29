package splice.desktop.steer

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.desktop.DoorAsk
import splice.desktop.DoorRoute
import splice.head.wire.LocalTool
import splice.head.wire.LocalToolReply
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path
import java.util.UUID

private const val STEP_INTERVAL_MS = 450_000L
private const val LIST_SESSIONS = "mcp__session_info__list_sessions"
private const val SEARCH = "ToolSearch"
private const val READY_MS = 3_000L
private const val BELL = "These threads have ended their turns, were stopped, or wait for the user: "
private const val RESUMED = "The app was quit while you were working. Please continue from where you left off."
private const val PHONE_WAKE = "Phone inbox: "
private const val SILENT_RETRY = "[Your previous response had no visible output. " +
    "Please continue and produce a user-visible response.]"

/** A disconnected client can leave a Ktor writer suspended until its next write. Do not spend a wake on it. */
internal class HelperHold(
    val token: String,
    private val call: ApplicationCall,
    private val file: Path,
    private val cli: String,
    private val origin: ProjectOrigin,
) {
    fun live(): Boolean = origin.owns(call, file, cli)
}

/** The helper keeps its native running query. Only this authenticated local Desktop turn can ring its main. */
public class HelperGateway(
    private val coordinator: ProjectCoordinator,
    private val clock: WallClock,
    private val origin: ProjectOrigin = DesktopProjectOrigin(),
) {
    private val replies = LocalToolReply()
    private val io = ProcessDispatchers().io()

    /** Return false for an ordinary turn: the existing provider gets the original request, tools and history. */
    public suspend fun answer(call: ApplicationCall, ask: DoorAsk, cli: String): Boolean = withContext(io) {
        val bindings = coordinator.book.all()
        if (bindings.isEmpty()) return@withContext false
        val tools = ask.request["tools"] as? JsonArray ?: return@withContext false
        val names = tools.mapNotNull { JsonScalars.str(it as? JsonObject, "name") }
        val tool = localStep(names) ?: return@withContext false
        val last = lastText(ask.request)
        val step = bindings.firstNotNullOfOrNull { select(it, cli, last) } ?: return@withContext false
        val stream = ask.request["stream"] == JsonPrimitive(true)
        val match = resolve(step, cli) ?: return@withContext false
        if (!origin.owns(call, match.file, cli)) return@withContext false
        replies.answer(call, ask.model, stream) {
            withContext(io) {
                if (match.helper) next(match, cli, last, tool, call) else delivery(match, cli, tool, names)
            }
        }
        true
    }

    internal suspend fun routed(call: ApplicationCall, ask: DoorAsk, cli: String, route: DoorRoute) {
        if (ask.toolless) return
        withContext(io) {
            coordinator.controls.routed(call, cli, ask, route, origin)
        }
    }

    private data class Match(val binding: ProjectBinding, val helper: Boolean)
    private data class Bound(val binding: ProjectBinding, val helper: Boolean, val file: Path)

    private fun select(binding: ProjectBinding, cli: String, last: String): Match? {
        if (!binding.enabled) return closing(binding, cli, last)
        val worker = binding.worker ?: return null
        if (worker.session == cli || starting(worker, last)) return Match(binding, true)
        val bell = binding.bell ?: return null
        return if (cli == binding.main.session) mainStep(binding, bell, last) else forwarded(binding, bell, cli, last)
    }

    private fun forwarded(binding: ProjectBinding, bell: HelperBell, cli: String, last: String): Match? {
        val recipient = cli == bell.destination?.session && last.contains(PHONE_WAKE + bell.token)
        return if (recipient) Match(binding, false) else null
    }

    private fun closing(binding: ProjectBinding, cli: String, last: String): Match? {
        val bell = binding.bell ?: return null
        val retry = last.contains(SILENT_RETRY)
        if (binding.worker?.session == cli && retry) return Match(binding, true)
        if (binding.main.session != cli || bell.turn == null) return null
        return Match(binding, false).takeIf { retry || last.contains(BELL + bell.predecessor) }
    }

    private fun mainStep(binding: ProjectBinding, bell: HelperBell, last: String): Match? {
        val destination = bell.destination?.target
        val fromWorker = !bell.forwarded && last.contains(BELL + bell.predecessor)
        val fromThread = bell.forwarded && destination?.let { last.contains(BELL + it) } == true
        return if (fromWorker || fromThread) Match(binding, false) else null
    }

    private fun starting(worker: HelperThread, last: String): Boolean {
        val launching = worker.phase == HelperPhase.CREATING || worker.phase == HelperPhase.STARTING
        return launching && last.contains(PHONE_WAKE + worker.token)
    }

    private suspend fun resolve(match: Match, cli: String): Bound? {
        val binding = match.binding
        if (match.helper) return resolveHelper(binding, cli)
        val destination = if (cli == binding.main.session) binding.main else binding.bell?.destination ?: return null
        val file = coordinator.chats.member(binding.main, destination) ?: return null
        return Bound(binding, false, file)
    }

    private suspend fun resolveHelper(binding: ProjectBinding, cli: String): Bound? {
        val worker = binding.worker ?: return null
        val row = if (worker.target == null) {
            withTimeoutOrNull(READY_MS) {
                coordinator.changes.first { current(worker.token)?.worker?.target != null }
                current(worker.token)
            }
        } else {
            binding
        } ?: return null
        val local = row.worker?.target ?: return null
        val address = ProjectAddress(row.main.space, local, cli)
        val file = coordinator.chats.workerFile(row, address) ?: return null
        return Bound(row, true, file)
    }

    private suspend fun next(
        match: Bound,
        cli: String,
        last: String,
        tool: LocalTool,
        call: ApplicationCall,
    ): LocalTool? {
        val binding = match.binding
        val worker = requireNotNull(binding.worker)
        return when (worker.phase) {
            HelperPhase.STARTING -> activate(worker, cli, tool)
            HelperPhase.WORKING -> if (last.contains(RESUMED)) {
                ring(binding.copy(worker = worker.copy(rotate = true)), binding)
            } else {
                hold(binding, worker, cli, HelperHold(worker.token, call, match.file, cli, origin), tool)
            }
            HelperPhase.PARKED -> null
            HelperPhase.RINGING, HelperPhase.STOPPED, HelperPhase.FAILED, HelperPhase.CREATING -> null
        }
    }

    private fun activate(worker: HelperThread, cli: String, tool: LocalTool): LocalTool? =
        coordinator.book.edit { rows ->
            val at = rows.indexOfFirst { it.worker == worker }
            if (at < 0) return@edit null
            rows[at] = rows[at].copy(worker = worker.copy(session = cli, phase = HelperPhase.WORKING))
            tool
        }

    private suspend fun delivery(match: Bound, cli: String, tool: LocalTool, names: List<String>): LocalTool? {
        val bell = match.binding.bell ?: return null
        if (bell.destination?.session != cli) return null
        val ready = withTimeoutOrNull(READY_MS) { coordinator.changes.first { coordinator.accepted(bell) } }
        if (!bell.choice) return tool
        val card = coordinator.decide(bell, ready != null && CLOSE_DECISION in names)
            ?: return tool.copy(id = bell.stepId)
        val choice = requireNotNull(card.choice)
        return LocalTool(
            bell.stepId,
            CLOSE_DECISION,
            buildJsonObject {
                put("message_id", card.id)
                put("chose", choice)
            },
        )
    }

    /** The connection waits on inbox changes, not a timer poll. A native tool keeps Desktop's turn active. */
    private suspend fun hold(
        binding: ProjectBinding,
        worker: HelperThread,
        cli: String,
        hold: HelperHold,
        tool: LocalTool,
    ): LocalTool? {
        coordinator.held[cli] = hold
        try {
            val now = clock()
            val due = maxOf(binding.renewAt, worker.allowance(now) ?: now)
            val interval = minOf(STEP_INTERVAL_MS, due - now)
            withTimeoutOrNull(interval) {
                coordinator.changes.first { shouldEnd(worker.token) }
            }
            val current = current(worker.token) ?: return null
            if (!hold.live()) return null
            return if (shouldEnd(worker.token)) ring(current, current) else tool
        } finally {
            coordinator.held.remove(cli, hold)
        }
    }

    private fun shouldEnd(token: String): Boolean {
        val binding = current(token) ?: return true
        val worker = binding.worker ?: return true
        val now = clock()
        return when {
            worker.phase != HelperPhase.WORKING -> true
            worker.allowance(now) != null -> false
            else -> now >= binding.renewAt || pendingWake(binding)
        }
    }

    private fun pendingWake(binding: ProjectBinding): Boolean {
        val bell = binding.bell
        // Rearming races the main's finish hook. Don't replace a wake before it can forward its target.
        if (bell != null && !bell.forwarded) return false
        val pending = coordinator.dispatchable(binding) ?: return false
        return pending.id != bell?.id
    }

    private fun ring(next: ProjectBinding, before: ProjectBinding): LocalTool? {
        val worker = requireNotNull(next.worker)
        if (worker.phase != HelperPhase.WORKING || coordinator.chats.stopped(worker)) return null
        val row = next.reserve(clock(), coordinator.dispatchable(next))
        if (coordinator.book.replace(before, row)) coordinator.changed()
        return null
    }

    private fun current(token: String): ProjectBinding? =
        coordinator.book.read().singleOrNull { it.worker?.token == token }

    /** Look up an existing tool, or ask the coordinator for zero rows. No file access, project content or prompt. */
    private fun localStep(names: List<String>): LocalTool? {
        val id = "toolu_${UUID.randomUUID()}"
        return when {
            SEARCH in names -> LocalTool(id, SEARCH, buildJsonObject { put("query", "select:Read") })
            LIST_SESSIONS in names -> LocalTool(id, LIST_SESSIONS, buildJsonObject { put("limit", 0) })
            else -> null
        }
    }

    private fun lastText(request: JsonObject): String {
        // Desktop can append a separate system environment row after the current user input.
        val messages = request["messages"] as? JsonArray ?: return ""
        val last = messages.asReversed().asSequence().filterIsInstance<JsonObject>()
            .firstOrNull { it["role"] != JsonPrimitive("system") } ?: return ""
        if (last["role"] != JsonPrimitive("user")) return ""
        val content = last["content"]
        if (content !is JsonArray) return JsonScalars.strIfString(content)
        return content.filterIsInstance<JsonObject>().filter { it["type"] == JsonPrimitive("text") }
            .joinToString("\n") { JsonScalars.strIfString(it["text"]) }
    }
}
