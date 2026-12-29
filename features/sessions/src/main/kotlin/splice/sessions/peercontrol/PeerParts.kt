package splice.sessions.peercontrol

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.harness.HarnessCatalog
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.http.JsonReply
import splice.sessions.note.ADDRESS_SCHEME
import splice.sessions.note.PeerTarget
import splice.sessions.note.PeerWire
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.share.client.RemotePeer
import splice.upstream.codemode.ProcessWaiter

internal const val PEER_GUIDE = "Optional local FYIs: post_peer_update (to=peerId, task, increasing revision, text) " +
    "or splice peer update TO TASK REV TEXT. Check read_peer_updates or splice peer updates at checkpoints. " +
    "Send work, questions, blockers and handoffs immediately."
internal const val PEER_NAME_PARAM: String = "name"
internal const val NO_PEER: String = "no peer has that name"
internal const val PEER_MAIL_UNWIRED: String = "peer messaging is not available in this build"
internal const val HELPER_NOT_RUNNING: String = "this peer's helper is not running"

// why: the status a send that never reached its target answers with, here and from another machine, which a sender
// reads to record the send as failed rather than refused.
internal const val UNAVAILABLE_STATUS: String = "unavailable"

// why: spec 1.1 and 3.4, the text cap after defusing; a route refuses a longer raw text with 413 before it is built.
// The same for a send from here and one from another machine.
private const val SEND_TEXT_MAX_BYTES: Int = 32_768
private const val HELPER_WAIT_MS = 1_000L

/** What came of a receipt: it went, it did not and can be tried again, or its sender has no inbox to send one to. */
public enum class ReceiptOutcome { SENT, FAILED, NO_RECIPIENT }

/** Reports final delivery of a Desktop project chat message back to the sender's receipt socket. */
public fun interface DesktopPeerReceipt {
    public suspend fun send(status: DeliveryStatus, detail: String?): ReceiptOutcome
}

/** Delivers a peer message directly to a Desktop project chat (`dp-...`) once its inbox accepted it. */
public fun interface DesktopProjectDelivery {
    public fun deliver(
        peer: String,
        msgId: String,
        senderName: String,
        text: String,
        receipt: DesktopPeerReceipt?,
    )

    /** An explicit acknowledgement from the authenticated Project inbox, not a cursor observed on disk. The read cursor
     *  has moved from [after] to [through] already. */
    public suspend fun acknowledge(peer: String, after: Long, through: Long) {}

    /** When the command of the message now journaled under [id] started, as the chat's own files show it; never an
     *  earlier message's. Never sends or acknowledges mail. */
    public fun confirmedAt(peer: String, id: String, sender: String): Long? = null
}

/** Shared view of the peer store and the optional local services. */
public data class PeerParts(
    public val store: PeerStore,
    public val registry: SessionSource,
    public val outbox: PeerOutbox?,
    public val services: PeerServiceSource,
    public val log: LogSink,
    private val catalog: HarnessCatalog? = null,
    public val seatd: SeatdPeerBridge? = null,
    public val desktopDelivery: DesktopProjectDelivery? = null,
) {
    internal val directory = PeerSeatDirectory()
    internal fun routingSnapshot(): PeerSnapshot = directory.routing(store.snapshot)

    internal fun registeredSeat(snapshot: PeerSnapshot, peer: PeerConfig, seats: List<SeatdSeat>): SeatdSeat? =
        seatd?.matchSeat(
            seats,
            peer.name,
            snapshot.nativeOwners[peer.name]?.pid,
            peer.sessionId,
            snapshot.labels[peer.name]?.seat,
        )

    internal val harnesses: HarnessCatalog get() = catalog ?: services.services().harnesses
    internal val helpers: PeerHelpers? get() = services.services().helpers
    internal val mail: PeerMail? get() = services.services().mail

    internal fun deliverToDesktop(
        outcome: SendOutcome,
        target: SessionRecord,
        sender: PeerSender,
        text: String,
    ) {
        val submitted = outcome as? SendOutcome.Submitted ?: return
        val peer = target.name?.takeIf { it.startsWith("dp-") } ?: return
        val receipt = if (sender.inbox) {
            desktopReceipt(peer, submitted.msgId, sender.name, sender.address)
        } else {
            null
        }
        // Match the envelope body the helper journals, including defused nested message tags.
        desktopDelivery?.deliver(peer, submitted.msgId, sender.name, PeerWire.defuse(text), receipt)
    }

    /** Resolve both helper sockets when the receipt is due, not when the send was queued. */
    public fun desktopReceipt(peer: String, id: String, sender: String, address: String): DesktopPeerReceipt? {
        val box = outbox ?: return null
        val supervisor = helpers ?: return null
        return DesktopPeerReceipt { status, detail ->
            val to = returnAddress(supervisor, peer, id, sender, address)
            val outcome = when {
                to == null -> ReceiptOutcome.FAILED
                !to.startsWith(ADDRESS_SCHEME) -> ReceiptOutcome.NO_RECIPIENT
                else -> {
                    val source = receiptHelper(supervisor, peer)
                    val sent = source != null && box.receipt(to, id, status, detail, source)
                    if (sent) ReceiptOutcome.SENT else ReceiptOutcome.FAILED
                }
            }
            if (outcome != ReceiptOutcome.SENT) {
                log("[desktop-peer] could not return a receipt for ${LogSafe.str(id)}\n")
            }
            outcome
        }
    }

    /** Where [sender] takes the receipt for [id]. A frame alone cannot redirect receipts. A native sender may have an
     *  unlisted return helper; its receipt goes there only if the sender's own outbox links [id] to this Project. Null
     *  when that helper is gone: the sender has an inbox, which can't be reached now. */
    private suspend fun returnAddress(
        supervisor: PeerHelpers,
        peer: String,
        id: String,
        sender: String,
        address: String,
    ): String? {
        val local = hasHelper(sender)
        val rebound = local && mail?.prior(sender, id)?.name == peer
        return if (rebound) receiptHelper(supervisor, sender)?.address else address
    }

    /** Whether [name] is registered now as a peer a helper runs for; one registered anew may no longer be. */
    private fun hasHelper(name: String): Boolean = store.get(name) != null && store.inboxRouting.runsHelper(name)

    private suspend fun receiptHelper(supervisor: PeerHelpers, name: String): PeerSender? {
        var running = supervisor.running(name)
        if (running == null) log("[desktop-peer] waiting for the receipt helper of ${LogSafe.str(name)}\n")
        val waiter = ProcessWaiter()
        while (running == null && hasHelper(name)) {
            waiter.wait(HELPER_WAIT_MS)
            running = supervisor.running(name)
        }
        return running?.let { PeerSender(it.socket, name) }
    }
}

/** One route's answer: its status, its JSON body, and the `Retry-After` seconds a 429 carries. */
internal data class PeerAnswer(val status: HttpStatusCode, val body: JsonObject, val retryAfter: Long? = null) {
    suspend fun send(call: ApplicationCall) {
        retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
        JsonReply(status, body.toString()).send(call)
    }
}

/** The answers both route families share. */
internal object PeerReplies {
    fun refuse(status: HttpStatusCode, reason: String, retryAfter: Long? = null): PeerAnswer =
        PeerAnswer(status, buildJsonObject { put("error", reason) }, retryAfter)

    fun unavailable(status: HttpStatusCode, reason: String): PeerAnswer =
        PeerAnswer(
            status,
            buildJsonObject {
                put("status", UNAVAILABLE_STATUS)
                put("reason", reason)
                put("error", reason)
            },
        )

    fun ok(status: HttpStatusCode, body: JsonObject): PeerAnswer = PeerAnswer(status, body)

    /** A plain name [to] that sessions on more than one of the owner's machines answer to: 409, with each one's
     *  address to send to instead (for two plain sessions of one name on one machine, each one's session id there). */
    fun choices(to: String, found: List<RemotePeer>): PeerAnswer {
        val repeated = found.groupingBy { it.address }.eachCount()
        val addresses = found
            .map { peer -> if ((repeated[peer.address] ?: 0) > 1) peer.idAddress(found) else peer.address }
            .distinct()
            .sorted()
        return PeerAnswer(
            HttpStatusCode.Conflict,
            buildJsonObject {
                put(
                    "error",
                    "'$to' is the name of a session on more than one of your machines; send to one of " +
                        addresses.joinToString(", "),
                )
                putJsonArray("choices") { addresses.forEach { add(JsonPrimitive(it)) } }
            },
        )
    }

    fun string(body: JsonObject?, key: String): String? =
        (body?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Why [text] may not be sent, or null when it may: never blank, at most [SEND_TEXT_MAX_BYTES] in UTF-8. */
    fun textRefusal(text: String): PeerAnswer? = when {
        text.isBlank() -> refuse(HttpStatusCode.BadRequest, "the text is empty")
        text.toByteArray(Charsets.UTF_8).size > SEND_TEXT_MAX_BYTES ->
            refuse(HttpStatusCode.PayloadTooLarge, "a text is at most $SEND_TEXT_MAX_BYTES bytes")
        else -> null
    }

    /** A target that is not one running session alone on its socket, answered with the resolver's reason. The one
     *  session a send may go to is delivered to, never answered here; it is said as a conflict should it come. */
    fun unresolved(target: PeerTarget): PeerAnswer = when (target) {
        is PeerTarget.One -> refuse(HttpStatusCode.Conflict, "the target is one session, to be delivered to")
        is PeerTarget.None -> unavailable(HttpStatusCode.NotFound, target.reason)
        is PeerTarget.Ambiguous -> refuse(HttpStatusCode.Conflict, target.reason)
        is PeerTarget.NotRunning -> unavailable(HttpStatusCode.Conflict, target.reason)
        is PeerTarget.NoSocket -> unavailable(HttpStatusCode.Conflict, target.reason)
        is PeerTarget.SharedSocket -> unavailable(HttpStatusCode.Conflict, target.reason)
    }

    /** What a delivery to [target] came to, as a send answers it: 200 delivered, 202 accepted or queued, or why not. */
    fun delivered(outcome: SendOutcome, target: SessionRecord): PeerAnswer = when (outcome) {
        is SendOutcome.Submitted -> {
            val status = if (outcome.submission == PeerSubmission.DELIVERED) {
                HttpStatusCode.OK
            } else {
                HttpStatusCode.Accepted
            }
            ok(status, sent(outcome.msgId, target.name, target.sessionId, outcome.submission.wire))
        }
        is SendOutcome.Refused -> unavailable(HttpStatusCode.fromValue(outcome.httpStatus), outcome.reason)
        is SendOutcome.Failed -> unavailable(HttpStatusCode.BadGateway, outcome.reason)
    }

    /** A send's answer: its id, how far it got, and the session it went to; [repeat] for an id's send answered again. */
    fun sent(msgId: String, name: String?, sessionId: String?, status: String, repeat: Boolean = false): JsonObject =
        buildJsonObject {
            put("msgId", msgId)
            put("coordination", PEER_GUIDE)
            put("status", status)
            putJsonObject("to") {
                put("name", name)
                put("sessionId", sessionId)
            }
            if (name?.startsWith("dp-") == true && status in setOf("accepted", "queued", "submitted")) {
                put("reason", "Queued for the current or next Project chat turn")
            }
            if (repeat) put("repeat", true)
        }
}
