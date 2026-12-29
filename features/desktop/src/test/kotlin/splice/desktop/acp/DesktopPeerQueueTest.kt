// What a sender is told of a message to a Desktop Antigravity session: nothing but `delivered` when the session takes
// it at once, `held` and then its end when it waits, and bounded admission when all slots are full.
package splice.desktop.acp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.LogSink
import splice.provider.antigravity.peer.DesktopPeerOutcome
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.ReceiptOutcome
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DesktopPeerQueueTest {
    private val queue = DesktopPeerQueue(Dispatchers.IO, LogSink {})

    /** One sender, and what it was told, in order. */
    private class Sender : DesktopPeerReceipt {
        private val told = Channel<Pair<DeliveryStatus, String?>>(Channel.UNLIMITED)

        override suspend fun send(status: DeliveryStatus, detail: String?): ReceiptOutcome {
            told.send(status to detail)
            return ReceiptOutcome.SENT
        }

        suspend fun next(): Pair<DeliveryStatus, String?> = withTimeout(WAIT_MS) { told.receive() }

        /** What it was told by now. */
        fun now(): Pair<DeliveryStatus, String?>? = told.tryReceive().getOrNull()
    }

    @Test
    fun `a message the session takes at once is only delivered`() = runBlocking {
        val sender = Sender()
        queue.add("hello", sender)
        queue.incoming.receive().outcome.complete(DesktopPeerOutcome.Delivered)
        assertEquals(DeliveryStatus.DELIVERED to null, sender.next())
        queue.close()
        assertNull(sender.now(), "nothing else is said")
    }

    @Test
    fun `a message that waits is held, then delivered`() = runBlocking {
        val sender = Sender()
        queue.add("hello", sender)
        val (status, why) = sender.next()
        assertEquals(DeliveryStatus.HELD, status)
        assertTrue("busy" in why.orEmpty(), why)
        queue.incoming.receive().outcome.complete(DesktopPeerOutcome.Delivered)
        assertEquals(DeliveryStatus.DELIVERED to null, sender.next())
    }

    @Test
    fun `a full inbox retains the next message until a slot opens`() = runBlocking {
        repeat(MOST) { queue.add("hello", Sender()) }
        val next = Sender()
        val waiting = async { queue.add("next", next) }
        assertEquals(DeliveryStatus.HELD, next.next().first)
        repeat(MOST) { queue.incoming.receive().outcome.complete(DesktopPeerOutcome.Delivered) }
        waiting.await()
        val last = queue.incoming.receive()
        assertEquals("next", last.content)
        last.outcome.complete(DesktopPeerOutcome.Delivered)
        assertEquals(DeliveryStatus.DELIVERED, next.next().first)
    }

    @Test
    fun `when the session ends every sender still waiting has been told before the process may go`() = runBlocking {
        val senders = List(MOST) { Sender() }
        senders.forEach { queue.add("hello", it) }
        senders.forEach { assertEquals(DeliveryStatus.HELD, it.next().first) }
        queue.close()
        senders.forEach { sender ->
            val (status, why) = checkNotNull(sender.now()) { "told by the time the queue is closed" }
            assertEquals(DeliveryStatus.DROPPED, status)
            assertTrue("the session ended" in why.orEmpty(), why)
        }
        val late = Sender()
        queue.add("too late", late)
        assertEquals(DeliveryStatus.DROPPED, checkNotNull(late.now()).first)

        // A session that ends on its queue's only thread is not held up.
        val worker = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        val alone = DesktopPeerQueue(worker.asCoroutineDispatcher(), LogSink {})
        worker.submit { alone.close() }.get(WAIT_MS, TimeUnit.MILLISECONDS)
        worker.shutdown()
    }
}

// How many messages may wait for one session.
private const val MOST = 100

// The longest a sender's next word is waited for.
private const val WAIT_MS = 10_000L
