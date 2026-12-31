package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import java.util.UUID

/** A signed message travels through the gateway's existing response. The caller retains the outbox.
 * This port follows a turn across HTTP tool callbacks. Only the ACP reader claims its input. */
public class DoorInput internal constructor(internal val session: String) {
    private val lock = Any()
    private var open = true
    private var pending: Delivery? = null
    private var submitted: Delivery? = null
    private var wake = CompletableDeferred<Unit>()

    private var generation = UUID.randomUUID().toString()

    /** Opaque cancellation target. A delayed press may still queue its words, but cannot stop a successor. */
    public val turn: String? get() = synchronized(lock) { generation.takeIf { open } }

    public fun offer(
        id: String,
        text: String,
        now: Boolean,
        turn: String,
        receipt: DoorInputReceipt,
    ): DoorInputEffect? = synchronized(lock) {
        if (!open || pending != null) return null
        if (submitted?.id == id) return null
        pending = Delivery(id, text, receipt)
        priority(now, turn)
    }

    /** A repeated press can upgrade only a pending message. It cannot interrupt its own answer. */
    public fun hurry(id: String, turn: String): DoorInputEffect? = synchronized(lock) {
        when (id) {
            pending?.id -> priority(true, turn)
            submitted?.id -> DoorInputEffect.CLAIMED
            else -> null
        }
    }

    private fun priority(now: Boolean, turn: String): DoorInputEffect {
        if (now && generation == turn) wake.complete(Unit)
        return if (wake.isCompleted) DoorInputEffect.NOW else DoorInputEffect.NEXT
    }

    /** The caller may withdraw only input the sole ACP reader hasn't claimed yet. */
    public fun withdraw(id: String): Boolean {
        val message = synchronized(lock) {
            pending?.takeIf { it.id == id && !wake.isCompleted }?.also { pending = null }
        } ?: return false
        message.receipt(DoorInputResult.MISSED)
        return true
    }

    public fun owns(id: String): Boolean = synchronized(lock) {
        pending?.id == id || submitted?.id == id
    }

    internal fun interrupt(): CompletableDeferred<Unit> = synchronized(lock) { wake }

    internal fun claim(): String? = synchronized(lock) {
        val message = pending ?: return null
        pending = null
        submitted = message
        generation = UUID.randomUUID().toString()
        wake = CompletableDeferred()
        message.text
    }

    internal fun settle(result: DoorInputResult) {
        val delivery = synchronized(lock) { submitted.also { submitted = null } }
        delivery?.receipt?.invoke(result)
    }

    internal fun close() {
        val unread = synchronized(lock) {
            open = false
            pending.also { pending = null }
        }
        try {
            settle(DoorInputResult.UNKNOWN)
        } finally {
            unread?.receipt?.invoke(DoorInputResult.MISSED)
        }
    }

    private data class Delivery(val id: String, val text: String, val receipt: DoorInputReceipt)
}

/** Scheduling outcome only. Provider delivery still requires its receipt. */
public enum class DoorInputEffect { NEXT, NOW, CLAIMED }

/** An ACP acknowledgement, a proven non-send, or loss of proof after a write. */
public enum class DoorInputResult { ENTERED, MISSED, UNKNOWN }

public fun interface DoorInputReceipt {
    public operator fun invoke(result: DoorInputResult)
}
