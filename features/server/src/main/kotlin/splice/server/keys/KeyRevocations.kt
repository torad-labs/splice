package splice.server.keys

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.Closeable

@Serializable
internal data class KeyRevocation(val person: String, @SerialName("revoked_at") val revokedAt: Long)

/**
 * Live notifications only. A subscriber reconciles via status on every connect, including after an overflow,
 * process restart or handover. No credentials, exact replay or timestamp cursor are exposed.
 */
internal class KeyRevocations {
    private val subscribers = LinkedHashSet<Subscription>()
    private var closed = false

    @Synchronized
    fun subscribe(): Subscription? {
        if (closed || subscribers.size >= MAX_SUBSCRIBERS) return null
        return Subscription().also { subscribers.add(it) }
    }

    /** Called only after the new key snapshot is durable and visible. Never waits for a subscriber. */
    fun published(change: KeyRevocation) {
        val listeners = synchronized(this) { subscribers.toList() }
        listeners.forEach { it.offer(change) }
    }

    /** Lifecycle owner calls this before waiting on the listener's drain. No new feed can open afterward. */
    fun shutdown() {
        val listeners = synchronized(this) {
            closed = true
            subscribers.toList()
        }
        listeners.forEach { it.stop() }
    }

    private fun removed(subscription: Subscription) {
        synchronized(this) { subscribers.remove(subscription) }
        subscription.stop()
    }

    inner class Subscription : Closeable {
        private val pending = Channel<KeyRevocation>(MAX_PENDING)
        val changes: ReceiveChannel<KeyRevocation> get() = pending

        fun offer(change: KeyRevocation) {
            if (pending.trySend(change).isFailure) stop()
        }

        fun stop() {
            pending.cancel()
        }

        override fun close() {
            removed(this)
        }
    }
}

// why: Absorb short revoke bursts without making a slow client delay durable mutations; lagging clients must resync.
private const val MAX_PENDING = 16

// why: Bound the streams and their queues held by one listener even if an admin opens many feeds.
private const val MAX_SUBSCRIBERS = 32
