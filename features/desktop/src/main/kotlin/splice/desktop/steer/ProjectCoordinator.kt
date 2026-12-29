package splice.desktop.steer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import splice.core.util.WallClock
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

private const val OPEN_HELPER = "Your message is saved; at the computer, choose … → Open in Claude once on this " +
    "Project's Phone messages (automatic) thread, not just the side panel."
private const val OPEN_MAIN = "Your message is saved; send a message in this Project's main chat at the computer."
private const val LAUNCH_GRACE_MS = 30_000L
private const val PERMISSION_EVENT = "permission"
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
    internal val held = ConcurrentHashMap<String, HelperHold>()
    private val hooks = HelperHooks(book, chats, clock)

    private class Permission(val turn: String, val owner: ProcessHandle) {
        val exit = owner.onExit()

        fun stopWatching() {
            exit.cancel(false)
        }
    }

    private data class Observed(val binding: ProjectBinding, val owner: ProcessHandle)

    private val permission = ConcurrentHashMap<String, Permission>()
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
        val enable = request.action == "enable"
        if (existing == null) {
            if (enable) rows.add(ProjectBinding(main))
        } else if (existing.enabled != enable) {
            // Keep the registered IDs hidden on the phone even while off. Invalidate any wake in flight.
            val worker = existing.worker?.takeIf { it.target != null }?.park()
            rows[rows.indexOf(existing)] = existing.copy(enabled = enable, worker = worker, bell = null)
        }
        true
    }

    /** Never accept an instruction or target from the mod. It reports facts or asks for a reserved operation. */
    public fun hook(poll: ProjectPoll, event: ProjectHook): HelperDispatch? {
        if (event.session.isBlank() || event.turn.isBlank()) return null
        if (event.event in setOf("start", "clear", "abort", "finish")) clearPermission(poll, event)
        val selection = inbox.controls.hook(poll, event)
        val reply = when (event.event) {
            "confirm" -> confirm(poll, event)
            PERMISSION_EVENT, "ready", "abort" -> {
                observe(poll, event)
                null
            }
            else -> handleTurn(poll, event)
        }
        return if (selection == null) reply else (reply ?: HelperDispatch()).copy(selection = selection)
    }

    internal val controls: ProjectControls get() = inbox.controls

    private fun handleTurn(poll: ProjectPoll, event: ProjectHook): HelperDispatch? {
        val reply = hooks.handle(poll, event)
        if (event.event == "start") {
            if (reply != null || bindRecipient(poll, event)) inbox.notifySession(event.session)
        }
        if (reply != null || event.event in setOf("result", "finish")) changed()
        return reply
    }

    /** A choice needs its own native wake, not an unrelated poll that happened to be open first. */
    internal fun admits(message: ProjectMessage, turn: String): Boolean {
        if (message.card?.choice == null) return true
        val binding = book.read().singleOrNull { chats.member(it.main, message.address()) != null } ?: return true
        val bell = binding.bell ?: return false
        return bell.id == message.id && bell.recipientTurn == turn
    }

    internal fun confirmation(message: ProjectMessage, turn: String): CardConfirmation? {
        val card = message.card?.takeUnless { it.kind == "own" } ?: return null
        val bell = book.read().mapNotNull { it.bell }.singleOrNull { it.id == message.id }
        val step = bell?.takeIf { it.choice && it.recipientTurn == turn }?.stepId
        return CardConfirmation(message.target, card, step)
    }

    private fun bindRecipient(poll: ProjectPoll, event: ProjectHook): Boolean {
        val token = event.token ?: return false
        val bell = observedBinding(poll, event.session)?.binding?.bell ?: return false
        if (!bell.forwarded || bell.destination?.session != event.session) return false
        if (bell.token != token || bell.recipientTurn != null) return false
        return book.settle(bell, bell.copy(recipientTurn = event.turn))
    }

    private fun confirm(poll: ProjectPoll, event: ProjectHook): HelperDispatch? {
        val ticket = event.token ?: return null
        if (event.confirmation == null) return null
        return HelperDispatch(ticket).takeIf { inbox.confirmedBy(ticket, event, poll) }
    }

    internal fun needsComputer(cli: String): Boolean = permission[cli]?.owner?.isAlive == true

    internal fun dispatchable(binding: ProjectBinding): ProjectMessage? {
        if (needsComputer(binding.main.session)) return null
        return inbox.queued(binding.main.space).asSequence()
            .filterNot { needsComputer(it.session) || it.target == binding.worker?.target }
            .filterNot { it.target == binding.parked?.target }
            .firstOrNull { chats.member(binding.main, it.address()) != null }
    }

    internal fun accepted(bell: HelperBell): Boolean {
        val target = bell.destination ?: return false
        val ticket = ready[target.session] ?: return false
        return inbox.ownsTicket(ticket, target, bell.id)
    }

    /** Close the three-second gate once, including on timeout. A late ready cannot change it on a retry. */
    internal fun decide(bell: HelperBell, confirmed: Boolean): ProjectCard? {
        val claimed = book.edit { rows ->
            val index = rows.indexOfFirst { it.bell?.token == bell.token }
            if (index < 0) return@edit null
            val current = requireNotNull(rows[index].bell)
            if (current.decided) return@edit null
            rows[index] = rows[index].copy(bell = current.copy(decided = true))
            current
        } ?: return null
        if (!confirmed) return null
        val session = claimed.destination?.session ?: return null
        val ticket = ready[session] ?: return null
        return inbox.openChoice(ticket, claimed)
    }

    internal fun describe(receipt: ProjectReceipt, address: ProjectAddress): ProjectReceipt {
        if (receipt.reason != null || receipt.delivery != "queued") return receipt
        if (needsComputer(address.session)) return receipt.copy(reason = PERMISSION)
        val binding = book.read().singleOrNull {
            it.main.space == address.space && chats.member(it.main, address) != null
        } ?: return receipt
        val status = statusOf(binding)
        return receipt.copy(reason = status.reason, retryAt = status.retryAt)
    }

    private fun status(main: ProjectAddress): HelperStatus {
        val binding = book.all().singleOrNull { it.main == main } ?: return HelperStatus("disabled")
        val registered = listOfNotNull(binding.worker?.target, binding.parked?.target)
        val status = if (binding.enabled) statusOf(binding) else HelperStatus("disabled")
        return status.copy(threads = registered)
    }

    private fun statusOf(binding: ProjectBinding): HelperStatus {
        val worker = binding.worker
        if (needsComputer(binding.main.session)) return HelperStatus(PERMISSION_EVENT, worker?.target, PERMISSION)
        if (worker == null || worker.phase == HelperPhase.PARKED) {
            return HelperStatus("enrolled", reason = "Waiting for the next Project main turn.")
        }
        return when {
            worker.phase == HelperPhase.STOPPED -> HelperStatus("stopped", worker.target, "The helper was stopped.")
            worker.phase == HelperPhase.FAILED -> HelperStatus("failed", worker.target, recovery(worker))
            worker.phase == HelperPhase.RINGING -> transition(binding, worker, "waking")
            worker.phase != HelperPhase.WORKING -> transition(binding, worker, "starting")
            else -> workingStatus(worker)
        }
    }

    private fun transition(binding: ProjectBinding, worker: HelperThread, phase: String): HelperStatus {
        val at = if (phase == "waking") worker.wakes.last() else binding.renewAt - helperRenewAfterMs
        return if (clock() - at < LAUNCH_GRACE_MS) {
            HelperStatus(phase, worker.target)
        } else {
            HelperStatus("interrupted", worker.target, recovery(worker))
        }
    }

    // A crash can sever Desktop just after the CLI took the wake, leaving a registered helper in RINGING.
    private fun recovery(worker: HelperThread): String =
        if (worker.target == null || chats.retired(worker)) OPEN_MAIN else OPEN_HELPER

    private fun workingStatus(worker: HelperThread): HelperStatus {
        val hold = worker.session?.let { held[it] }
        if (hold?.token != worker.token || !hold.live()) {
            return HelperStatus("interrupted", worker.target, recovery(worker))
        }
        val retry = worker.allowance(clock()) ?: return HelperStatus("ready", worker.target)
        return HelperStatus("limited", worker.target, "Waiting for the next Desktop wake slot.", retry)
    }

    private fun clearPermission(poll: ProjectPoll, event: ProjectHook) {
        val session = event.session
        if (event.event == "abort" || event.event == "finish") ready.remove(session)
        val waiting = permission[session] ?: return
        // A new authenticated turn supersedes a lost finish. A late clear cannot release its successor.
        val clears = if (event.event == "start") waiting.turn != event.turn else waiting.turn == event.turn
        if (!clears || observedBinding(poll, session) == null) return
        if (permission.remove(session, waiting)) {
            waiting.stopWatching()
            inbox.notifySession(session)
        }
    }

    private fun observe(poll: ProjectPoll, event: ProjectHook) {
        val cli = event.session
        if (event.event == "ready") {
            val ticket = event.token ?: return
            if (inbox.confirmedBy(ticket, event, poll)) {
                ready[cli] = ticket
                changed()
            }
            return
        }
        val binding = observedBinding(poll, cli) ?: return
        observeBound(binding, event)
    }

    private fun observedBinding(poll: ProjectPoll, cli: String): Observed? =
        book.read().mapNotNull { binding ->
            val file = chats.owner(binding.main, cli) ?: return@mapNotNull null
            poll.owner(file, cli)?.let { Observed(binding, it) }
        }.singleOrNull()

    private fun observeBound(observed: Observed, event: ProjectHook) {
        val binding = observed.binding
        if (event.event == PERMISSION_EVENT) {
            val waiting = Permission(event.turn, observed.owner)
            permission.put(event.session, waiting)?.stopWatching()
            // A crashed CLI cannot send a clear. Wake the held helper even if no new poll arrives.
            waiting.exit.thenRun {
                if (permission.remove(event.session, waiting)) changed()
            }
        } else if (event.session == binding.main.session) {
            binding.bell?.takeIf { it.turn == event.turn }?.let { book.settle(it, null) }
        } else {
            val worker = binding.worker ?: return
            if (worker.session != event.session) return
            book.replace(binding, binding.copy(worker = worker.copy(phase = HelperPhase.STOPPED)))
        }
        changed()
    }
}
