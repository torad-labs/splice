// NEW: split from McpChildWriter — bounded never-queued reverse replies with one coalesced wakeup.
package splice.control.mcp

import java.util.concurrent.ScheduledFuture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal data class McpReverseReply(
    val requestId: Long,
    val target: McpWriteTarget,
    val encoded: String,
    val bytes: Long,
    val budget: Duration,
    var retrying: Boolean = false,
)

internal fun interface McpReverseReplyHeld {
    operator fun invoke(requestId: Long, target: McpWriteTarget): Boolean
}

internal fun interface McpReverseReplyAttempt {
    operator fun invoke(reply: McpReverseReply): Boolean
}

/** Holds bounded never-queued reverse responses with one coalesced wakeup, independent of writer completion races. */
internal class McpReverseReplies<L : Any>(
    private val lock: L,
    private val held: McpReverseReplyHeld,
    private val attempt: McpReverseReplyAttempt,
    private val failures: McpWriteFailures,
) {
    private val replies = LinkedHashMap<Long, McpReverseReply>()
    private var retainedBytes = 0L
    private var wakeup: ScheduledFuture<*>? = null

    fun retain(reply: McpReverseReply): Boolean = synchronized(lock) {
        val byteRoom = reply.bytes <= MAX_RETAINED_REPLY_BYTES &&
            retainedBytes <= MAX_RETAINED_REPLY_BYTES - reply.bytes
        when {
            !held(reply.requestId, reply.target) -> false
            replies.containsKey(reply.requestId) -> false
            !byteRoom -> false
            else -> {
                replies[reply.requestId] = reply
                retainedBytes += reply.bytes
                scheduleRetry()
                true
            }
        }
    }

    fun retry() {
        val reply = synchronized(lock) {
            replies.values.firstOrNull { !it.retrying && held(it.requestId, it.target) }?.also { it.retrying = true }
        } ?: return
        val queued = attempt(reply)
        synchronized(lock) {
            val retained = replies[reply.requestId]
            if (retained === reply) {
                if (queued) {
                    replies.remove(reply.requestId)
                    retainedBytes -= reply.bytes
                } else {
                    retained.retrying = false
                }
            }
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (wakeup != null) return
        if (replies.values.none { !it.retrying && held(it.requestId, it.target) }) return
        wakeup = failures.schedule(HOSTED_REPLY_RETRY_MS.milliseconds, McpWriteExpired(::retryScheduled))
    }

    private fun retryScheduled() {
        synchronized(lock) { wakeup = null }
        retry()
    }

    fun close() = synchronized(lock) {
        wakeup?.cancel(false)
        wakeup = null
        replies.clear()
        retainedBytes = 0L
    }

    fun exited(target: McpWriteTarget) = synchronized(lock) {
        replies.values.filter { it.target === target }.forEach { reply ->
            replies.remove(reply.requestId)
            retainedBytes -= reply.bytes
        }
    }
}
