package splice.desktop.steer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import splice.core.util.WallClock
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private const val OPEN_HELPER = "Your message is saved; open Phone messages (automatic) once at the computer."
private const val PERMISSION = "A permission question is open in Claude Desktop; answer it at the computer."

/** One durable enrollment per explicitly selected main. Presence in Desktop or a signed send is not enrollment. */
public class ProjectCoordinator internal constructor(
    directory: Path,
    paths: SignedSteerPaths,
    private val clock: WallClock,
    private val inbox: ProjectInbox,
) {
    internal val book = ProjectHelpers(directory)
    internal val chats = HelperChats(paths)
    internal val changes = MutableStateFlow(0L)
    internal val held = ConcurrentHashMap<String, String>()
    private val hooks = HelperHooks(book, chats, clock)
    private val permission = ConcurrentHashMap<String, String>()
    private val ready = ConcurrentHashMap<String, String>()

    internal fun changed() {
        changes.update { it + 1 }
    }

    /** This operation requires the management key itself. Disabling never deletes or archives a Desktop thread. */
    public fun configure(request: HelperRequest): HelperStatus {
        val main = request.main
        if (request.action == "status") return status(main)
        if (request.action == "enable" && chats.mainFile(main) == null) return HelperStatus("unknown_chat")
        if (request.action !in setOf("enable", "disable")) return HelperStatus("invalid")
        if (!configureBinding(request)) return HelperStatus("different_main")
        changed()
        return status(main)
    }

    private fun configureBinding(request: HelperRequest): Boolean = book.edit { rows ->
        val main = request.main
        val existing = rows.firstOrNull { it.main.target == main.target || it.main.session == main.session }
        if (existing != null && existing.main != main) return@edit false
        if (request.action == "disable") {
            rows.removeIf { it.main == main }
        } else if (existing == null) {
            rows.add(ProjectBinding(main))
        }
        true
    }

    /** Never accept an instruction or target from the mod. It reports facts or asks for a reserved operation. */
    public fun hook(poll: ProjectPoll, event: ProjectHook): HelperDispatch? {
        if (event.session.isBlank() || event.turn.isBlank()) return null
        val reply = when (event.event) {
            "permission", "clear", "ready", "abort" -> {
                observe(poll, event)
                null
            }
            else -> hooks.handle(poll, event)
        }
        if (reply != null || event.event == "result") changed()
        return reply
    }

    internal fun dispatchable(binding: ProjectBinding): ProjectMessage? =
        inbox.queued(binding.main.space).firstOrNull { message ->
            message.target != binding.worker?.target && chats.member(binding.main, message.address()) != null
        }

    internal fun accepted(bell: HelperBell): Boolean {
        val target = bell.destination ?: return false
        val ticket = ready[target.session] ?: return false
        return inbox.ownsTicket(ticket, target, bell.id)
    }

    internal fun describe(receipt: ProjectReceipt, address: ProjectAddress): ProjectReceipt {
        if (receipt.reason != null || receipt.delivery != "queued") return receipt
        if (permission.containsKey(address.session)) return receipt.copy(reason = PERMISSION)
        val binding = book.read().singleOrNull {
            it.main.space == address.space && chats.member(it.main, address) != null
        } ?: return receipt
        val status = statusOf(binding)
        return receipt.copy(reason = status.reason, retryAt = status.retryAt)
    }

    private fun status(main: ProjectAddress): HelperStatus {
        val binding = book.read().singleOrNull { it.main == main } ?: return HelperStatus("disabled")
        return statusOf(binding)
    }

    private fun statusOf(binding: ProjectBinding): HelperStatus {
        val worker = binding.worker
            ?: return HelperStatus("enrolled", reason = "Waiting for the next Project main turn.")
        return when {
            permission.containsKey(binding.main.session) -> HelperStatus("permission", worker.target, PERMISSION)
            worker.phase == HelperPhase.STOPPED -> HelperStatus("stopped", worker.target, "The helper was stopped.")
            worker.phase == HelperPhase.FAILED -> HelperStatus("failed", worker.target, OPEN_HELPER)
            worker.phase == HelperPhase.RINGING -> HelperStatus("waking", worker.target)
            worker.phase != HelperPhase.WORKING -> HelperStatus("starting", worker.target)
            else -> workingStatus(worker)
        }
    }

    private fun workingStatus(worker: HelperThread): HelperStatus {
        if (worker.session?.let { held[it] } != worker.token) {
            return HelperStatus("interrupted", worker.target, OPEN_HELPER)
        }
        val retry = worker.allowance(clock()) ?: return HelperStatus("ready", worker.target)
        return HelperStatus("limited", worker.target, "Waiting for the next Desktop wake slot.", retry)
    }

    private fun observe(poll: ProjectPoll, event: ProjectHook) {
        val cli = event.session
        if (event.event == "clear") {
            permission.remove(cli, event.turn)
            return
        }
        if (event.event == "ready") {
            val ticket = event.token ?: return
            if (inbox.confirmedBy(ticket, cli, poll)) {
                ready[cli] = ticket
                changed()
            }
            return
        }
        val binding = observedBinding(poll, cli) ?: return
        observeBound(binding, event)
    }

    private fun observedBinding(poll: ProjectPoll, cli: String): ProjectBinding? {
        val binding = book.read().firstOrNull { it.worker?.session == cli || it.main.session == cli } ?: return null
        val address = if (cli == binding.main.session) {
            binding.main
        } else {
            binding.worker?.target?.let { chats.thread(binding.main, it) } ?: return null
        }
        val file = chats.member(binding.main, address) ?: return null
        return binding.takeIf { poll.owns(file, cli) }
    }

    private fun observeBound(binding: ProjectBinding, event: ProjectHook) {
        if (event.event == "permission") {
            permission[event.session] = event.turn
        } else {
            val worker = binding.worker ?: return
            if (worker.session != event.session) return
            book.replace(binding, binding.copy(worker = worker.copy(phase = HelperPhase.STOPPED)))
        }
        changed()
    }
}
