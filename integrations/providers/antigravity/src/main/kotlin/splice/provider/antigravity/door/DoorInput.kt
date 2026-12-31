package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred

/** A signed message travels through the gateway's existing response. The caller retains the outbox.
 * This port lasts only as long as the request that owns the ACP reader. */
public class DoorInput internal constructor(internal val session: String) {
    private val lock = Any()
    private var open = true
    private var pending: Delivery? = null
    private var submitted: Delivery? = null
    private var wake = CompletableDeferred<Unit>()

    /** Reserve one delivery only after its durable receipt has been claimed. No second queue. */
    public fun offer(id: String, text: String, now: Boolean, receipt: DoorInputReceipt): Boolean =
        synchronized(lock) {
            if (!open || pending != null || submitted?.id == id) return false
            pending = Delivery(id, text, receipt)
            if (now) wake.complete(Unit)
            true
        }

    /** Repeated presses upgrade the exact same message. Never interrupt its own answer. */
    public fun hurry(id: String) {
        synchronized(lock) {
            if (pending?.id == id) wake.complete(Unit)
        }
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

    internal fun waiting(): Boolean = synchronized(lock) { pending != null }

    internal fun next(): String? = synchronized(lock) {
        val message = pending ?: return null
        pending = null
        submitted = message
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

    private class Delivery(val id: String, val text: String, val receipt: DoorInputReceipt)
}

/** An ACP acknowledgement, a proven non-send, or loss of proof after a write. */
public enum class DoorInputResult { ENTERED, MISSED, UNKNOWN }

public fun interface DoorInputReceipt {
    public operator fun invoke(result: DoorInputResult)
}
