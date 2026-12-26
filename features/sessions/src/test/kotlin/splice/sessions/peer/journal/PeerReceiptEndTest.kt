// The receipts for a peer's own sends as `peer status` reads them: a `held` one stands until the message's end is
// known and never hides it, and a session that answers everything it held at once loses none of its answers.
package splice.sessions.peer.journal

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.InboundFrame
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peer.store.SenderCheck
import splice.sessions.registry.SessionRecord
import java.nio.file.Path

private const val AGY = "uds:/run/user/1000/cc-socks/42.sock"

class PeerReceiptEndTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }
    private val agy = SenderCheck(null, "s-agy", AGY, null, registered = true)
    private val journal by lazy { PeerJournal(dir, log) }

    /** No time passes, so each rate allows its burst and nothing more. */
    private val inbox by lazy {
        PeerInbox(journal, Silent, PeerSender("/run/user/1000/cc-socks/7.sock", "harbor"), log, ElapsedClock { 0L })
    }

    private object Silent : PeerOutbox {
        override suspend fun send(
            target: SessionRecord,
            text: String,
            sender: PeerSender,
            msgId: String?,
        ): SendOutcome = SendOutcome.Submitted("unused")

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean = true
    }

    @Test
    fun `a held message reads as held until its end comes`() {
        hear("m-1", DeliveryStatus.HELD, "the session is busy")
        assertEquals("held" to "the session is busy", read("m-1"))
        hear("m-1", DeliveryStatus.DROPPED, "the session ended")
        assertEquals("dropped" to "the session ended", read("m-1"))
    }

    @Test
    fun `a held receipt that is journaled after the message's end does not hide it`() {
        hear("m-1", DeliveryStatus.DELIVERED, null)
        hear("m-1", DeliveryStatus.HELD, "the session is busy")
        assertEquals("delivered" to null, read("m-1"))
    }

    @Test
    fun `a hundred held messages that all end at once are all known, while a burst of messages is still limited`() {
        val ids = (1..100).map { "m-$it" }
        ids.forEach { hear(it, DeliveryStatus.HELD, null) }
        ids.forEach { hear(it, DeliveryStatus.DROPPED, "the session ended") }
        assertEquals(setOf("dropped"), ids.map { read(it)?.first }.toSet())

        val answers = (1..21).map { n ->
            runBlocking { inbox.onMessage(InboundFrame.Message("in-$n", AGY, null, "text $n"), agy) }
        }
        assertEquals(List(20) { DeliveryStatus.DELIVERED } + DeliveryStatus.REFUSED, answers)
    }

    private fun hear(id: String, status: DeliveryStatus, detail: String?) = runBlocking {
        inbox.onReceipt(InboundFrame.Receipt(id, status, detail, AGY), agy)
    }

    private fun read(id: String): Pair<String, String?>? = journal.receiptFor(id)?.let { it.status to it.detail }
}
