// NEW: desktop-antigravity peer inbox queue (docs/specs/desktop-antigravity.md). Keeps the messages a Desktop
// Antigravity session has not taken yet, in the order they came, and tells each sender what becomes of its message:
// `held` while it waits, then `delivered`, or why it was lost. Waiting has no time limit; how many wait does.
package splice.desktop.acp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.provider.antigravity.peer.DesktopPeerMessage
import splice.provider.antigravity.peer.DesktopPeerOutcome
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.InboundFrame
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.upstream.LifecycleScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// why: one peer's largest send burst is 100 (`splice peer limit`), and 100 texts of 32 KiB stay near 3 MB.
private const val ACP_PEER_WAITING_MAX = 100

// why: an idle session takes a message within milliseconds; past this it is busy, and its sender hears so at once.
private const val ACP_PEER_HELD_AFTER_MS = 250L

// why: a receipt is one local socket write; this bounds a session's end by a sender that does not read.
private const val ACP_PEER_LAST_RECEIPTS_MS = 2_000L

private const val ACP_PEER_HELD_DETAIL = "the session is busy and takes this message when its current answer ends"
private const val ACP_PEER_CLOSED_DETAIL = "the session ended before it took this message"

/** The messages waiting for one session, their senders told on [io]. */
internal class DesktopPeerQueue(
    io: CoroutineDispatcher,
    private val log: LogSink,
    private val transfer: TransferWriter? = null,
) {
    @Volatile private var switching = false

    /** Outlives the session's own scope, so that a session that ends or fails still tells every sender. */
    private val telling = LifecycleScope(io)
    private val waiting = Channel<DesktopPeerMessage>(ACP_PEER_WAITING_MAX) { message ->
        unclaimed(message)
    }

    public val incoming: ReceiveChannel<DesktopPeerMessage> get() = waiting

    /** A full queue backpressures the bounded set of socket readers. Never discard an admitted envelope. */
    public suspend fun add(content: String, sender: DesktopPeerReceipt, frame: InboundFrame.Message? = null) {
        val message = DesktopPeerMessage(content) { frame != null && transfer?.append(frame) == true }
        val queued = waiting.trySend(message)
        if (queued.isClosed) {
            if (switching) {
                message.handOver()
                follow(message, sender)
            } else {
                sender.send(DeliveryStatus.DROPPED, ACP_PEER_CLOSED_DETAIL)
            }
            return
        }
        telling.launch { follow(message, sender) }
        if (!queued.isSuccess) {
            try {
                waiting.send(message)
            } catch (closed: ClosedSendChannelException) {
                HandledFailures.record("desktop.peer.admission_ended", closed, log)
                if (!message.outcome.isCompleted) unclaimed(message)
            }
        }
    }

    private fun unclaimed(message: DesktopPeerMessage) {
        if (switching) {
            message.handOver()
        } else {
            message.outcome.complete(
                DesktopPeerOutcome.Dropped(ACP_PEER_CLOSED_DETAIL),
            )
        }
    }

    /** No more receives by agy. Drain buffered messages and suspended sends in their original order. */
    fun handOver() {
        switching = true
        waiting.close()
        while (true) {
            val message = waiting.tryReceive().getOrNull() ?: break
            message.handOver()
        }
    }

    /** Ends the queue: every message still waiting is lost, and its sender is told before this returns, because the
     *  process may end right after. The wait runs on the calling thread with a limit of its own, so it also ends when
     *  the caller holds the only thread the senders could be told on. */
    public fun close() {
        waiting.cancel()
        val untold = telling.coroutineContext.job.children.toList()
        val told = CountDownLatch(untold.size)
        untold.forEach { sender -> sender.invokeOnCompletion { told.countDown() } }
        if (!told.await(ACP_PEER_LAST_RECEIPTS_MS, TimeUnit.MILLISECONDS)) {
            log("[antigravity] the session ended before every waiting message's sender was told\n")
        }
    }

    private suspend fun follow(message: DesktopPeerMessage, sender: DesktopPeerReceipt) {
        val soon = withTimeoutOrNull(ACP_PEER_HELD_AFTER_MS) { message.outcome.await() }
        if (soon == null) sender.send(DeliveryStatus.HELD, ACP_PEER_HELD_DETAIL)
        when (val outcome = message.outcome.await()) {
            DesktopPeerOutcome.Transferred -> if (soon != null) {
                sender.send(DeliveryStatus.HELD, "the message is waiting for the new model's peer inbox")
            }
            DesktopPeerOutcome.Delivered -> sender.send(DeliveryStatus.DELIVERED, null)
            is DesktopPeerOutcome.Dropped -> sender.send(DeliveryStatus.DROPPED, outcome.detail)
        }
    }
}
