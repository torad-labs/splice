// NEW: Oct 27, 2026, moved out of PeerSelfRoutes.kt with the send's new parts (docs/specs/peer-messaging.md 3.3,
// docs/peers.md "Send as the peer"): POST /api/peers/self/send. It resolves the target, checks scope and rate, and sends
// as the principal's peer through its running helper. A caller's id makes the send idempotent and a pin ties it to the
// process its target was resolved to (PeerSendRequest); the rate is the peer's own limit (PeerLimits).
package splice.app.control.peer

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.http.JsonBody
import splice.sessions.note.PeerTarget
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord

// why: spec 1.1 and 3.4, the text cap after defusing; the route refuses a longer raw text with 413 before it is built.
private const val SEND_TEXT_MAX_BYTES = 32_768

// why: a send under a caller's id holds one of this many locks, picked by its peer and id, so the locks take the
// same memory however many ids pass; two ids that pick the same lock only wait out each other's send.
private const val ID_LOCKS = 256

/** One send's text and its optional parts, and how its id met this peer's earlier sends. */
private data class Sending(val text: String, val request: PeerSendRequest, val turn: IdTurn)

internal class PeerSendRoute(
    private val parts: PeerParts,
    private val rate: PeerSendRate,
    private val limits: PeerLimits,
) {
    private val store = parts.store
    private val drivers = HarnessPeerDrivers(parts)
    private val jsonBody = JsonBody()
    private val idLocks = Array(ID_LOCKS) { Mutex() }

    suspend fun send(call: ApplicationCall, principal: PeerPrincipal) {
        sendAnswer(principal, jsonBody.parse(call)).send(call)
    }

    suspend fun sendAnswer(principal: PeerPrincipal, body: JsonObject?): PeerAnswer {
        val config = store.get(principal) ?: return PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized")
        val to = PeerReplies.string(body, "to")?.trim()?.takeIf { it.isNotEmpty() }
        val text = PeerReplies.string(body, "text")
        if (to == null || text == null) {
            return PeerReplies.refuse(HttpStatusCode.BadRequest, "body must be {\"to\": …, \"text\": …}")
        }
        return textRefusal(text) ?: requested(principal, config, to, text, body)
    }

    /** The id and pin read, then the id's earlier sends met: a repeat answers the first send again. A send under an
     *  id holds that id's lock from this read to the record of its own send (PR #247's review), so of the sends under
     *  one id that arrive together only the first goes, and each of the others finds it and answers it again. */
    private suspend fun requested(
        principal: PeerPrincipal,
        config: PeerConfig,
        to: String,
        text: String,
        body: JsonObject?,
    ): PeerAnswer {
        val request = PeerSendRequests.of(body, text)
        val malformed = request.refusal(body)
        val id = request.id?.takeIf { malformed == null }
        return oneAtATime(config.name, id) {
            val prior = id?.let { parts.mail?.prior(config.name, it) }
            val turn = PeerSendRequests.turn(prior, request, to)
            when {
                malformed != null -> PeerReplies.refuse(HttpStatusCode.BadRequest, malformed)
                turn is IdTurn.Taken -> PeerReplies.refuse(HttpStatusCode.Conflict, turn.reason)
                turn == IdTurn.Repeat && prior != null -> PeerReplies.ok(
                    HttpStatusCode.OK,
                    sent(request.id.orEmpty(), prior.name, prior.sessionId, prior.submission, repeat = true),
                )
                else -> resolved(principal, drivers.resolve(to), Sending(text, request, turn))
            }
        }
    }

    /** [block] under the lock [peer] and [id] pick, or at once for a send with no id, which waits on no other send. */
    private suspend inline fun <T> oneAtATime(peer: String, id: String?, block: () -> T): T =
        if (id == null) block() else idLocks[(peer to id).hashCode().mod(ID_LOCKS)].withLock(action = block)

    /** A target that is not one running session alone on its socket is refused with the resolver's reason. */
    private suspend fun resolved(
        principal: PeerPrincipal,
        resolution: HarnessPeerResolution,
        sending: Sending,
    ): PeerAnswer =
        when (val target = resolution.target) {
            is PeerTarget.One -> deliver(principal, target.record, sending, resolution)
            is PeerTarget.None -> PeerReplies.unavailable(HttpStatusCode.NotFound, target.reason)
            is PeerTarget.Ambiguous -> PeerReplies.refuse(HttpStatusCode.Conflict, target.reason)
            is PeerTarget.NotRunning -> PeerReplies.unavailable(HttpStatusCode.Conflict, target.reason)
            is PeerTarget.NoSocket -> PeerReplies.unavailable(HttpStatusCode.Conflict, target.reason)
            is PeerTarget.SharedSocket -> PeerReplies.unavailable(HttpStatusCode.Conflict, target.reason)
        }

    private fun textRefusal(text: String): PeerAnswer? = when {
        text.isBlank() -> PeerReplies.refuse(HttpStatusCode.BadRequest, "the text is empty")
        text.toByteArray(Charsets.UTF_8).size > SEND_TEXT_MAX_BYTES ->
            PeerReplies.refuse(HttpStatusCode.PayloadTooLarge, "a text is at most $SEND_TEXT_MAX_BYTES bytes")
        else -> null
    }

    /** Scope, the pin and the id, then rate, then the helper: spec 3.3's order, after the target resolved. */
    private suspend fun deliver(
        principal: PeerPrincipal,
        target: SessionRecord,
        sending: Sending,
        resolution: HarnessPeerResolution,
    ): PeerAnswer {
        val snap = store.snapshot
        val config = snap.resolve(principal) ?: return PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized")
        val refusal = refusal(config, target, sending, resolution.seat, snap)
        if (refusal != null) return refusal
        val wait = rate.take(config.name, limits.of(config.name))
        return if (wait is SendAllowance.Wait) {
            PeerReplies.refuse(HttpStatusCode.TooManyRequests, "over the send rate", wait.seconds)
        } else {
            val sender = sender(config, snap)
            if (sender == null) {
                PeerReplies.unavailable(HttpStatusCode.ServiceUnavailable, HELPER_NOT_RUNNING)
            } else {
                val message = HarnessPeerMessage(
                    target = target,
                    text = sending.text,
                    sender = sender,
                    id = sending.request.id,
                    local = resolution.local,
                )
                submit(config, sending, message)
            }
        }
    }

    /** A native-inbox peer's receipts go to its return helper's journal, and its replies to its session's own inbox,
     *  which is the only one its conversation reads. */
    private suspend fun sender(config: PeerConfig, snap: PeerSnapshot): PeerSender? {
        val name = config.name
        return if (name in snap.nativeInboxes) {
            nativeSender(name, snap)
        } else {
            parts.helpers?.running(name)?.socket?.let { PeerSender(it, name) }
        }
    }

    private suspend fun nativeSender(name: String, snap: PeerSnapshot): PeerSender? {
        val inbox = drivers.ownerRecord(name, snap)?.process?.messagingSocketPath ?: return null
        val receipts = if (store.inboxRouting.usesReturnHelper(snap, name)) {
            receiptSocket(name) ?: if (parts.helpers == null) inbox else null
        } else {
            inbox
        }
        return receipts?.let { PeerSender(it, name, replySocket = inbox) }
    }

    private suspend fun receiptSocket(name: String): String? {
        val helpers = parts.helpers ?: return null
        return helpers.running(name)?.socket ?: run {
            helpers.start(name)
            helpers.running(name)?.socket
        }
    }

    private fun refusal(
        config: PeerConfig,
        target: SessionRecord,
        sending: Sending,
        seat: SeatdSeat? = null,
        snap: PeerSnapshot = store.snapshot,
    ): PeerAnswer? {
        val moved = PeerSendRequests.targetRefusal(target, sending.request, sending.turn)
        val targetLabel = target.name?.let(snap.labels::get)
        val aliases = listOfNotNull(
            seat?.seat,
            seat?.hostSession,
            seat?.pid?.let { "cc-$it" },
            targetLabel?.seat,
            targetLabel?.displayName,
        )
        return when {
            isSelfTarget(config, target, seat, snap) ->
                PeerReplies.refuse(HttpStatusCode.Conflict, "the target is this peer itself")
            !store.mayReach(config, target.name, target.sessionId, aliases) ->
                PeerReplies.refuse(HttpStatusCode.Forbidden, "the target is outside this peer's sendTo")
            moved != null -> PeerReplies.refuse(HttpStatusCode.Conflict, moved)
            else -> null
        }
    }

    private fun isSelfTarget(
        config: PeerConfig,
        target: SessionRecord,
        seat: SeatdSeat?,
        snap: PeerSnapshot,
    ): Boolean {
        val ownerPid = snap.nativeOwners[config.name]?.pid
        val callerSeat = snap.labels[config.name]?.seat
        val samePid = ownerPid != null && target.process.pid == ownerPid
        val sameSeat = seat != null && callerSeat != null && seat.seat == callerSeat
        return target.sessionId == config.sessionId || samePid || sameSeat
    }

    /** The sender is the principal's registration and its running helper, never anything from the request. */
    private suspend fun submit(config: PeerConfig, sending: Sending, message: HarnessPeerMessage): PeerAnswer {
        val target = message.target
        val request = sending.request
        val outcome = drivers.deliver(message)
        val msgId = (outcome as? SendOutcome.Submitted)?.msgId ?: request.id
        val bytes = sending.text.toByteArray(Charsets.UTF_8).size
        parts.mail?.recordSend(config.name, SentRecord(msgId, target, bytes, outcome, request.digest))
        return when (outcome) {
            is SendOutcome.Submitted -> {
                val status = if (outcome.submission == PeerSubmission.DELIVERED) {
                    HttpStatusCode.OK
                } else {
                    HttpStatusCode.Accepted
                }
                PeerReplies.ok(status, sent(outcome.msgId, target.name, target.sessionId, outcome.submission.wire))
            }
            is SendOutcome.Refused ->
                PeerReplies.unavailable(HttpStatusCode.fromValue(outcome.httpStatus), outcome.reason)
            is SendOutcome.Failed -> PeerReplies.unavailable(HttpStatusCode.BadGateway, outcome.reason)
        }
    }

    private fun sent(
        msgId: String,
        name: String?,
        sessionId: String?,
        status: String,
        repeat: Boolean = false,
    ): JsonObject =
        buildJsonObject {
            put("msgId", msgId)
            put("status", status)
            putJsonObject("to") {
                put("name", name)
                put("sessionId", sessionId)
            }
            if (repeat) put("repeat", true)
        }
}
