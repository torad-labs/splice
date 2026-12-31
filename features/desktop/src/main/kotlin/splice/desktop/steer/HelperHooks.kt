package splice.desktop.steer

import kotlinx.serialization.Serializable
import splice.core.util.WallClock
import java.util.UUID

/** Sent by the native mod. No prompt, card text, permission answer or user-supplied destination. */
@Serializable
public data class ProjectHook(
    val session: String,
    val turn: String,
    val event: String,
    val notice: String? = null,
    val token: String? = null,
    val thread: String? = null,
    val restarted: Boolean = false,
    val failed: Boolean = false,
    val confirmation: CardConfirmation? = null,
    val displaced: Boolean = false,
)

/** An opaque coordination message only. Human input goes exclusively to its destination's own waiter. */
@Serializable
public data class HelperDispatch(val token: String, val thread: String? = null)

internal class HelperHooks(
    private val book: ProjectHelpers,
    private val chats: HelperChats,
    private val clock: WallClock,
) {
    private val local = Regex("local_[0-9a-fA-F-]{36}")

    fun handle(poll: ProjectPoll, event: ProjectHook): HelperDispatch? {
        val binding = book.all().singleOrNull { it.main.session == event.session } ?: return null
        val file = chats.mainFile(binding.main) ?: return null
        if (!poll.owns(file, event.session)) return null
        return if (binding.enabled) {
            active(binding, event)
        } else {
            binding.bell?.let { closing(it, event) }
            null
        }
    }

    private fun active(binding: ProjectBinding, event: ProjectHook): HelperDispatch? =
        when (event.event) {
            "start" -> begin(binding, event)
            "result" -> result(binding, event)
            "finish" -> forward(binding, event)
            else -> null
        }

    private fun closing(bell: HelperBell, event: ProjectHook) {
        when (event.event) {
            "start" -> if (bell.predecessor == event.notice) book.settle(bell, bell.copy(turn = event.turn))
            "finish", "abort" -> if (bell.turn == event.turn) book.settle(bell, null)
        }
    }

    /** Reserve before returning an instruction. An ordinary turn is sufficient only for initial enrollment. */
    private fun begin(binding: ProjectBinding, event: ProjectHook): HelperDispatch? {
        val bell = binding.bell
        if (bell?.forwarded == true && event.notice == bell.destination?.target) {
            // Desktop can retry a silent response inside this same turn. Keep the notice local until finish.
            if (bell.turn == null) book.settle(bell, bell.copy(turn = event.turn))
            return null
        }
        val current = binding.worker?.takeUnless { it.phase == HelperPhase.PARKED }
        if (current != null && !expected(binding, event)) return null
        val plan = successor(binding) ?: return null
        val token = UUID.randomUUID().toString()
        val worker = plan.worker?.copy(token = token, phase = HelperPhase.STARTING, rotate = false)
            ?: HelperThread(token, HelperPhase.CREATING)
        val next = plan.copy(
            worker = worker,
            bell = bell?.copy(
                turn = event.turn,
                recipientTurn = event.turn.takeIf { bell.destination == binding.main },
            ),
            renewAt = clock() + helperRenewAfterMs,
        )
        return HelperDispatch(token, worker.target).takeIf { book.replace(binding, next) }
    }

    // A continued thread retains Desktop's unseen-continuation mark for the life of the process. Switch
    // to the other registered ID, which was idle at restart. The retired row uses no working slot.
    private fun successor(binding: ProjectBinding): ProjectBinding? {
        val current = binding.worker ?: return binding
        if (current.phase == HelperPhase.PARKED) {
            if (chats.retired(current)) return binding.copy(worker = null)
            if (!chats.reusable(binding.main, current)) return null
        }
        return if (current.rotate) rotate(binding, current) else binding
    }

    private fun rotate(binding: ProjectBinding, current: HelperThread): ProjectBinding? {
        val next = binding.parked?.takeUnless(chats::retired)
        if (next != null && !chats.reusable(binding.main, next)) return null
        return binding.copy(worker = next, parked = current.copy(rotate = false))
    }

    private fun expected(binding: ProjectBinding, event: ProjectHook): Boolean {
        val worker = binding.worker ?: return false
        val bell = binding.bell ?: return false
        if (worker.phase != HelperPhase.RINGING || worker.target != bell.predecessor) return false
        if (bell.turn != null || chats.stopped(worker)) return false
        return event.notice == bell.predecessor || event.restarted
    }

    private fun result(binding: ProjectBinding, event: ProjectHook): HelperDispatch? {
        val worker = binding.worker ?: return null
        if (worker.token != event.token) return null
        val updated = when {
            event.failed -> worker.copy(phase = HelperPhase.FAILED)
            worker.phase != HelperPhase.CREATING -> return null
            event.thread?.matches(local) != true -> worker.copy(phase = HelperPhase.FAILED)
            else -> worker.copy(target = event.thread, phase = HelperPhase.STARTING)
        }
        book.replace(binding, binding.copy(worker = updated))
        return null
    }

    /** The native main relays only an opaque wake. This is not a receipt for the signed words. */
    private fun forward(binding: ProjectBinding, event: ProjectHook): HelperDispatch? {
        val bell = binding.bell ?: return null
        if (bell.turn != event.turn) return null
        val destination = bell.destination?.takeIf { it != binding.main && chats.member(binding.main, it) != null }
        if (bell.forwarded || destination == null) {
            book.settle(bell, null)
            return null
        }
        return HelperDispatch(bell.token, destination.target).takeIf {
            book.settle(bell, bell.copy(turn = null, forwarded = true))
        }
    }
}
