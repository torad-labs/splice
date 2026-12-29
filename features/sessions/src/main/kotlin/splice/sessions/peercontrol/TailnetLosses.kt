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
import splice.sessions.peer.store.InboundFrame
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.upstream.Waiter
import java.util.concurrent.ConcurrentHashMap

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
    /** One message's id, and the session on another machine that wrote it, by its [RemotePeer.key]. */
    private data class CarriedKey(val peer: String, val id: String)

    /** [waits] once the recipient said that it holds the message. */
    private data class Carried(val recipient: String, val opening: String, val waits: Boolean = false)

    private val lock = Any()
    private val carried = LinkedHashMap<CarriedKey, Carried>()

    /** One lock for each other machine: the rate a line waits for is that machine's own. */
    private val sending = ConcurrentHashMap<String, Mutex>()

    /** Remembers that [message] went to a session here as from [peer], until a receipt says how it ended. */
    fun carries(peer: RemotePeer, message: CarriedMessage) {
        synchronized(lock) {
            carried[CarriedKey(peer.key, message.id)] = Carried(message.recipient, message.opening)
            if (carried.size > CARRIED_KEPT) carried.remove(carried.keys.first())
        }
    }

    /** The recipient of [peer]'s message [id] holds it: how it ends is still to come. */
    fun held(peer: RemotePeer, id: String) {
        synchronized(lock) { carried.computeIfPresent(CarriedKey(peer.key, id)) { _, kept -> kept.copy(waits = true) } }
    }

    /** Whether a message from the session with [peerKey] is held here. */
    fun waiting(peerKey: String): Boolean =
        synchronized(lock) { carried.any { (key, message) -> message.waits && key.peer == peerKey } }

    /** A receipt that says how [peer]'s message ended. One that was lost is told to [peer], once. */
    suspend fun ended(peer: RemotePeer, receipt: InboundFrame.Receipt) {
        val id = receipt.origMsgId.orEmpty()
        val message = synchronized(lock) { carried.remove(CarriedKey(peer.key, id)) }
        when {
            !receipt.status.lost -> Unit
            message == null -> log("[peers] a receipt to ${LogSafe.str(peer.address)} names no message it sent\n")
            else -> tell(peer, line(id, message, receipt))
        }
    }

    /** The id is in the line because Claude Code drops a text it had from the same sender within 30 seconds, and two
     *  messages may begin alike. */
    private fun line(id: String, message: Carried, receipt: InboundFrame.Receipt): String {
        val why = receipt.detail?.let { ": " + it.trim().replace(LINE_SPACE, " ") }.orEmpty()
        return "Your message to ${message.recipient} was not delivered (${receipt.status.wire}$why). " +
            "It was message $id and began: \"${message.opening}\""
    }

    /** Sends [text] to [peer]. The other machine takes only so many unnamed messages a minute, so a session that ends
     *  with many waiting has its lines sent one after another, each when there is room for it. A line there is no room
     *  for after [ROOM_TRIES] is given up on, so that the next one gets its turn. */
    private suspend fun tell(peer: RemotePeer, text: String) {
        val body = buildJsonObject {
            put("to", peer.target)
            put("text", text)
        }
        val reply = sending.computeIfAbsent(peer.machine) { Mutex() }.withLock {
            var answer = tailnet.send(peer.machine, body)
            var tries = 1
            while (overRate(answer) && tries < ROOM_TRIES) {
                tries++
                waiter.wait(ROOM_FOR_ONE_MS)
                answer = tailnet.send(peer.machine, body)
            }
            answer
        }
        val refused = when (reply) {
            is TailnetPeerReply.Answered -> TailnetAnswers.refusal(reply)
            is TailnetPeerReply.Unavailable -> reply.reason
        }
        val outcome = refused?.let { "could not be told its message was lost: $it" } ?: "was told its message was lost"
        log("[peers] ${LogSafe.str(peer.address)} ${LogSafe.str(outcome)}\n")
    }

    private fun overRate(reply: TailnetPeerReply): Boolean =
        reply is TailnetPeerReply.Answered && reply.status == HttpStatusCode.TooManyRequests.value
}

private val LINE_SPACE = Regex("\\s+")

// why: enough to know one's own message again; the line stays one short line.
private const val OPENING_CHARS = 80

// why: a Claude Code session sends no receipt for a message it took, so most entries are never settled; an entry is a
// name and a short line, so this many stay near a megabyte, and the oldest goes first.
private const val CARRIED_KEPT = 4_096

// why: the other machine's rate gives one sender a send a second (PeerLimit's 60 a minute).
private const val ROOM_FOR_ONE_MS = 1_000L

// why: room comes back a send a second, so a machine still without any after a minute is not going to say when.
private const val ROOM_TRIES = 60
