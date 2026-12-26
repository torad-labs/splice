// NEW: Dec 25, 2026 (docs/peers.md, "When a message is lost"). A message from a session on another of the owner's
// machines goes to a session here as from its stand-in, so the receipts for it come to the stand-in. One that says the
// message was lost is passed on to the session that wrote it, over the send both machines already speak, as one plain
// line. The line names no sender, so it arrives as from this machine's shell, with no address a receipt could go to:
// should it be lost itself, nothing comes back, and two machines never answer each other's lines.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.InboundFrame
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.upstream.Waiter

/** A message from another machine as it goes to a session here: its [id] on the wire, the name its writer knows the
 *  [recipient] by, and its [text]. */
internal data class CarriedMessage(val id: String, val recipient: String, val text: String) {
    /** The start of the text on one line, by which its writer knows the message again. */
    val opening: String = text.trim().replace(LINE_SPACE, " ").let { line ->
        if (line.length > OPENING_CHARS) line.take(OPENING_CHARS) + "…" else line
    }
}

/** What the stand-ins remember of the messages they carried, and the line a writer gets when one was lost. */
internal class TailnetLosses(
    private val log: LogSink,
    private val tailnet: TailnetPeerSends,
    private val waiter: Waiter,
) {
    private data class Carried(val recipient: String, val opening: String)

    private val lock = Any()
    private val carried = LinkedHashMap<String, Carried>()
    private val sending = Mutex()

    /** Remembers that [message] went to a session here as from [peer], until a receipt says how it ended. */
    fun carries(peer: RemotePeer, message: CarriedMessage) {
        synchronized(lock) {
            carried[key(peer, message.id)] = Carried(message.recipient, message.opening)
            if (carried.size > CARRIED_KEPT) carried.remove(carried.keys.first())
        }
    }

    /** A receipt that came to [peer]'s stand-in. A held message is still to end; one that was lost is told to [peer]
     *  once. */
    suspend fun heard(peer: RemotePeer, receipt: InboundFrame.Receipt) {
        if (receipt.status == DeliveryStatus.HELD) return
        val message = synchronized(lock) { carried.remove(key(peer, receipt.origMsgId.orEmpty())) }
        when {
            !receipt.status.lost -> Unit
            message == null -> log("[peers] a receipt to ${LogSafe.str(peer.address)} names no message it sent\n")
            else -> tell(peer, line(message, receipt))
        }
    }

    private fun line(message: Carried, receipt: InboundFrame.Receipt): String {
        val why = receipt.detail?.let { ": " + it.trim().replace(LINE_SPACE, " ") }.orEmpty()
        return "Your message to ${message.recipient} was not delivered (${receipt.status.wire}$why). " +
            "It began: \"${message.opening}\""
    }

    /** Sends [text] to [peer]. The other machine takes only so many unnamed messages a minute, so a session that ends
     *  with many waiting has its lines sent one after another, each when there is room for it. */
    private suspend fun tell(peer: RemotePeer, text: String) {
        val body = buildJsonObject {
            put("to", peer.target)
            put("text", text)
        }
        val reply = sending.withLock {
            var answer = tailnet.send(peer.machine, body)
            while (overRate(answer)) {
                waiter.wait(ROOM_FOR_ONE_MS)
                answer = tailnet.send(peer.machine, body)
            }
            answer
        }
        val refused = when (reply) {
            is TailnetPeerReply.Answered -> PeerReplies.string(reply.body, "error")
            is TailnetPeerReply.Unavailable -> reply.reason
        }
        val outcome = refused?.let { "could not be told its message was lost: $it" } ?: "was told its message was lost"
        log("[peers] ${LogSafe.str(peer.address)} ${LogSafe.str(outcome)}\n")
    }

    private fun overRate(reply: TailnetPeerReply): Boolean =
        reply is TailnetPeerReply.Answered && reply.status == HttpStatusCode.TooManyRequests.value

    private fun key(peer: RemotePeer, id: String): String = "${peer.key}\n$id"
}

private val LINE_SPACE = Regex("\\s+")

// why: enough to know one's own message again; the line stays one short line.
private const val OPENING_CHARS = 80

// why: a Claude Code session sends no receipt for a message it took, so most entries are never settled; an entry is a
// name and a short line, so this many stay near a megabyte, and the oldest goes first.
private const val CARRIED_KEPT = 4_096

// why: the other machine's rate gives one sender a send a second (PeerLimit's 60 a minute).
private const val ROOM_FOR_ONE_MS = 1_000L
