package splice.desktop.steer

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.desktop.DoorAsk
import splice.head.wire.LocalTool
import splice.head.wire.LocalToolReply
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path

private const val READ_INTERVAL_MS = 450_000L
private const val READY_MS = 3_000L
private const val BELL = "These threads have ended their turns, were stopped, or wait for the user: "
private const val RESUMED = "The app was quit while you were working. Please continue from where you left off."
private const val PHONE_WAKE = "Phone inbox: "

/** The helper keeps its native running query. Only this authenticated local Desktop turn can ring its main. */
public class HelperGateway(
    private val coordinator: ProjectCoordinator,
    private val clock: WallClock,
    private val origin: ProjectOrigin = DesktopProjectOrigin(),
) {
    private val book = coordinator.book
    private val chats = coordinator.chats
    private val replies = LocalToolReply()
    private val io = ProcessDispatchers().io()

    /** Return false for an ordinary turn: the existing provider gets the original request, tools and history. */
    public suspend fun answer(call: ApplicationCall, ask: DoorAsk, cli: String): Boolean = withContext(io) {
        val bindings = book.read()
        if (bindings.isEmpty() || !hasRead(ask.request)) return@withContext false
        val last = lastText(ask.request)
        val step = bindings.firstNotNullOfOrNull { select(it, cli, last) } ?: return@withContext false
        val stream = ask.request["stream"] == JsonPrimitive(true)
        val match = resolve(step, cli) ?: return@withContext false
        if (!origin.owns(call, match.file, cli)) return@withContext false
        replies.answer(call, ask.model, stream) {
            withContext(io) { next(match, cli, last) }
        }
        true
    }

    private data class Match(val binding: ProjectBinding, val helper: Boolean)
    private data class Bound(val binding: ProjectBinding, val helper: Boolean, val file: Path)

    private fun select(binding: ProjectBinding, cli: String, last: String): Match? {
        val worker = binding.worker ?: return null
        if (worker.session == cli || starting(worker, last)) return Match(binding, true)
        val bell = binding.bell ?: return null
        val main = cli == binding.main.session && last.contains(BELL + bell.predecessor)
        val forwarded = cli == bell.destination?.session && last.contains(PHONE_WAKE + bell.token)
        return if (main || forwarded) Match(binding, false) else null
    }

    private fun starting(worker: HelperThread, last: String): Boolean {
        val launching = worker.phase == HelperPhase.CREATING || worker.phase == HelperPhase.STARTING
        return launching && last.contains(PHONE_WAKE + worker.token)
    }

    private suspend fun resolve(match: Match, cli: String): Bound? {
        val binding = match.binding
        if (match.helper) return resolveHelper(binding, cli)
        val destination = if (cli == binding.main.session) binding.main else binding.bell?.destination ?: return null
        val file = chats.member(binding.main, destination) ?: return null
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
        val file = chats.workerFile(row, address) ?: return null
        return Bound(row, true, file)
    }

    private suspend fun next(match: Bound, cli: String, last: String): LocalTool? {
        if (!match.helper) return delivery(match, cli)
        val binding = match.binding
        val worker = requireNotNull(binding.worker)
        return when {
            worker.phase == HelperPhase.RINGING -> null
            worker.phase == HelperPhase.STOPPED -> null
            last.contains(RESUMED) -> ring(binding.copy(worker = worker.copy(rotate = true)), binding)
            worker.phase == HelperPhase.STARTING -> activate(match, worker, cli)
            worker.phase == HelperPhase.WORKING -> hold(binding, worker, cli, match.file)
            else -> null
        }
    }

    private fun activate(match: Bound, worker: HelperThread, cli: String): LocalTool? {
        val active = worker.copy(session = cli, phase = HelperPhase.WORKING)
        if (!book.replace(match.binding, match.binding.copy(worker = active))) return null
        return chats.step(match.file)
    }

    private suspend fun delivery(match: Bound, cli: String): LocalTool? {
        val bell = match.binding.bell ?: return null
        if (bell.destination?.session != cli) return null
        withTimeoutOrNull(READY_MS) { coordinator.changes.first { coordinator.accepted(bell) } }
        return chats.step(match.file)
    }

    /** The model connection waits on inbox changes, not a timer poll. A real Read keeps Desktop's turn active. */
    private suspend fun hold(binding: ProjectBinding, worker: HelperThread, cli: String, file: Path): LocalTool? {
        coordinator.held[cli] = worker.token
        try {
            val now = clock()
            val due = maxOf(binding.renewAt, worker.allowance(now) ?: now)
            val interval = minOf(READ_INTERVAL_MS, due - now)
            withTimeoutOrNull(interval) {
                coordinator.changes.first { shouldEnd(worker.token) }
            }
            val current = current(worker.token) ?: return null
            return if (shouldEnd(worker.token)) ring(current, current) else chats.step(file)
        } finally {
            coordinator.held.remove(cli, worker.token)
        }
    }

    private fun shouldEnd(token: String): Boolean {
        val binding = current(token) ?: return true
        val worker = binding.worker ?: return true
        if (worker.phase != HelperPhase.WORKING) return true
        val now = clock()
        if (worker.allowance(now) != null) return false
        val pending = coordinator.dispatchable(binding)
        return now >= binding.renewAt || (pending != null && pending.id != binding.bell?.id)
    }

    private fun ring(next: ProjectBinding, before: ProjectBinding): LocalTool? {
        val worker = requireNotNull(next.worker)
        if (worker.phase != HelperPhase.WORKING || chats.stopped(worker)) return null
        val row = next.reserve(clock(), coordinator.dispatchable(next))
        if (book.replace(before, row)) coordinator.changed()
        return null
    }

    private fun current(token: String): ProjectBinding? = book.read().singleOrNull { it.worker?.token == token }

    private fun hasRead(request: JsonObject): Boolean {
        val tools = request["tools"] as? JsonArray ?: return false
        return tools.any { (it as? JsonObject)?.get("name") == JsonPrimitive("Read") }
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
