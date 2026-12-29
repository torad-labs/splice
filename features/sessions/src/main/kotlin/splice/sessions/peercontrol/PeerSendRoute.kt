// NEW: Oct 27, 2026, moved out of PeerSelfRoutes.kt with the send's new parts (docs/specs/peer-messaging.md 3.3,
// docs/peers.md "Send as the peer"): POST /api/peers/self/send. It resolves the target, checks scope and rate, and sends
// as the principal's peer through its running helper. A caller's id makes the send idempotent and a pin ties it to the
// process its target was resolved to (PeerSendRequest); the rate is the peer's own limit (PeerLimits).
//
// Dec 21, 2026 (docs/peers.md, "Message a session on another machine"): a target `<peer>@<machine>` naming another
// machine of the tailnet is posted to that machine's share listener, after this peer's own scope (which must name the
// whole address, or `*`) and rate, with `from` this peer's registered name and never the request's. The other
// machine's answer is this one's. A target with no `@`, or `@` this machine, is the local send it always was.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 7): a target
// with no `@` that nothing here answers to is looked for among the sessions on this machine's owner's other machines:
// one match is sent to over the tailnet as above, several are answered 409 with their `<name>@<machine>` to choose
// from, and none is today's 404. The scope a plain name meets is the plain name's (or the whole address's).
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): a plain Claude Code session on
// another machine is found by its session name, spaces and all, as a peer is by its plain name, and the message names
// its session id as the `to` that machine reads, since a name need not be unique there; so does `<name>@<machine>`
// when the directory holds one such session there by that name. The scope still meets the name a person wrote.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.http.JsonBody
import splice.sessions.note.PeerTarget
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import splice.share.client.PeerDestination
import splice.share.client.TailnetPeerReply

// why: a send under a caller's id holds one of this many locks, picked by its peer and id, so the locks take the
// same memory however many ids pass; two ids that pick the same lock only wait out each other's send.
private const val ID_LOCKS = 256

/** One send: its target as the caller named it, its text and its optional parts, and how its id met this peer's
 *  earlier sends. */
private data class Sending(val to: String, val text: String, val request: PeerSendRequest, val turn: IdTurn)

public class PeerSendRoute(
    private val parts: PeerParts,
    private val rate: PeerSendRate,
    private val limits: PeerLimits,
    private val tailnet: TailnetPeerSends,
    desktopDiscovery: DesktopProjectChatDiscovery? = null,
) {
    private val store = parts.store

    /** How a target is resolved and a message delivered here; the tailnet inbox delivers through the same. */
    public val drivers: HarnessPeerDrivers = HarnessPeerDrivers(parts, desktopDiscovery)

    /** The sessions on the owner's other machines as rows of this machine's lists. */
    public val rows: TailnetPeerRows = TailnetPeerRows(parts, tailnet)
    private val jsonBody = JsonBody()
    private val idLocks = Array(ID_LOCKS) { Mutex() }

    public suspend fun send(call: ApplicationCall, principal: PeerPrincipal) {
        sendAnswer(principal, jsonBody.parse(call)).send(call)
    }

    private fun unauthorized(): PeerAnswer = PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized")

    internal suspend fun sendAnswer(principal: PeerPrincipal, body: JsonObject?): PeerAnswer {
        if (store.get(principal) == null) return unauthorized()
        val to = PeerReplies.string(body, "to")?.trim()?.takeIf { it.isNotEmpty() }
        val text = PeerReplies.string(body, "text")
        if (to == null || text == null) {
            return PeerReplies.refuse(HttpStatusCode.BadRequest, "body must be {\"to\": …, \"text\": …}")
        }
        PeerReplies.textRefusal(text)?.let { return it }
        return when (val destination = tailnet.destination(to)) {
            is PeerDestination.Malformed -> PeerReplies.refuse(HttpStatusCode.BadRequest, destination.reason)
            is PeerDestination.Here -> requested(principal, destination.target, text, body)
            is PeerDestination.Machine ->
                requested(principal, destination.address, text, body, onWire(destination))
        }
    }

    /** The id and pin read, then the id's earlier sends met: a repeat answers the first send again. A send under an
     *  id holds that id's lock from this read to the record of its own send (PR #247's review), so of the sends under
     *  one id that arrive together only the first goes, and each of the others finds it and answers it again. A send
     *  to [remote], another machine, goes there once this peer's scope and rate allow it. */
    private suspend fun requested(
        principal: PeerPrincipal,
        to: String,
        text: String,
        body: JsonObject?,
        remote: PeerDestination.Machine? = null,
    ): PeerAnswer {
        val request = PeerSendRequests.of(body, text)
        val malformed = request.refusal(body)
        val id = request.id?.takeIf { malformed == null }
        return oneAtATime(principal.name, id) {
            // The other machines were asked, and an earlier send under the id waited for, since the key was checked.
            if (store.get(principal) == null) {
                return@oneAtATime unauthorized()
            }
            val prior = id?.let { parts.mail?.prior(principal.name, it) }
            val turn = PeerSendRequests.turn(prior, request, to)
            when {
                malformed != null -> PeerReplies.refuse(HttpStatusCode.BadRequest, malformed)
                turn is IdTurn.Taken -> PeerReplies.refuse(HttpStatusCode.Conflict, turn.reason)
                turn == IdTurn.Repeat && prior != null -> PeerReplies.ok(
                    HttpStatusCode.OK,
                    PeerReplies.sent(
                        request.id.orEmpty(),
                        prior.name,
                        prior.sessionId,
                        prior.submission,
                        repeat = true,
                    ),
                )
                remote != null -> forward(principal, remote, Sending(to, text, request, turn))
                else -> here(principal, Sending(to, text, request, turn))
            }
        }
    }

    /** A target that names no machine: a session here first, as it always was. Only when nothing here answers to it
     *  are the owner's other machines asked: one session there is sent to over the tailnet, several are answered with
     *  their addresses to choose from, and none is the local miss. */
    private suspend fun here(principal: PeerPrincipal, sending: Sending): PeerAnswer {
        val to = sending.to
        val resolution = drivers.resolve(to)
        if (resolution.target !is PeerTarget.None) return resolved(principal, resolution, sending)
        val found = tailnet.remote(to)
        val only = found.singleOrNull()
        return when {
            found.isEmpty() -> PeerReplies.unresolved(resolution.target)
            only != null ->
                forward(principal, PeerDestination.Machine(only.name, only.machine, only.target), sending, to)
            else -> PeerReplies.choices(to, found)
        }
    }

    /** `POST /api/peers/locate` {"to"}: where a send to `to` would go, for a caller with no peer of its own (`splice
     *  peer send` from a shell): `{"where": "here"}`, `{"where": "machine", "peer", "machine"}`, several sessions on
     *  other machines (409, with `choices`), or none (404). Nothing is sent. */
    public suspend fun locate(call: ApplicationCall) {
        val to = PeerReplies.string(jsonBody.parse(call), "to")?.trim()?.takeIf { it.isNotEmpty() }
        val answer = if (to == null) {
            PeerReplies.refuse(HttpStatusCode.BadRequest, "body must be {\"to\": …}")
        } else {
            located(to)
        }
        answer.send(call)
    }

    private suspend fun located(to: String): PeerAnswer {
        val target = when (val destination = tailnet.destination(to)) {
            is PeerDestination.Malformed -> return PeerReplies.refuse(HttpStatusCode.BadRequest, destination.reason)
            is PeerDestination.Machine -> return PeerReplies.ok(HttpStatusCode.OK, where(onWire(destination)))
            is PeerDestination.Here -> destination.target
        }
        val local = drivers.resolve(target).target
        if (local !is PeerTarget.None) {
            return PeerReplies.ok(
                HttpStatusCode.OK,
                buildJsonObject { put("where", "here") },
            )
        }
        val found = tailnet.remote(target)
        val only = found.singleOrNull()
        return when {
            found.isEmpty() -> PeerReplies.unresolved(local)
            only != null ->
                PeerReplies.ok(HttpStatusCode.OK, where(PeerDestination.Machine(only.name, only.machine, only.target)))
            else -> PeerReplies.choices(target, found)
        }
    }

    /** Where [remote] is, and the `to` a message to it names there (a plain session's id, else `peer`). */
    private fun where(remote: PeerDestination.Machine): JsonObject = buildJsonObject {
        put("where", "machine")
        put("peer", remote.peer)
        put("machine", remote.machine)
        put("to", remote.to)
    }

    /** [remote] with the `to` its machine reads: the session id of the one plain session the directory holds there
     *  that [remote]'s name answers to, else the name as written, which that machine resolves as it does any. */
    private suspend fun onWire(remote: PeerDestination.Machine): PeerDestination.Machine {
        val session = tailnet.directory()
            .filter { it.machine == remote.machine && it.sessionId != null && it.answers(remote.peer) }
            .singleOrNull()
        return session?.let { remote.copy(to = it.target) } ?: remote
    }

    /** [block] under the lock [peer] and [id] pick, or at once for a send with no id, which waits on no other send. */
    private suspend inline fun <T> oneAtATime(peer: String, id: String?, block: () -> T): T =
        if (id == null) block() else idLocks[(peer to id).hashCode().mod(ID_LOCKS)].withLock(action = block)

    /** A target that is not one running session alone on its socket is refused with the resolver's reason. */
    private suspend fun resolved(
        principal: PeerPrincipal,
        resolution: HarnessPeerResolution,
        sending: Sending,
    ): PeerAnswer = when (val target = resolution.target) {
        is PeerTarget.One -> deliver(principal, target.record, sending, resolution)
        is PeerTarget.None, is PeerTarget.Ambiguous, is PeerTarget.NotRunning, is PeerTarget.NoSocket,
        is PeerTarget.SharedSocket,
        -> PeerReplies.unresolved(target)
    }

    /** Scope, then rate, then the other machine: the order a local send keeps, with the other machine's own target
     *  resolution standing in for this one's. The sender is this peer's registered name, never the request's. A send
     *  by a [plain] name the directory found meets the scope by that name, or by the whole address. Asking the other
     *  machines and waiting for the id's turn take a while, so the registration and its scope are read here. */
    private suspend fun forward(
        principal: PeerPrincipal,
        remote: PeerDestination.Machine,
        sending: Sending,
        plain: String? = null,
    ): PeerAnswer {
        val config = store.get(principal) ?: return unauthorized()
        val byName = plain != null && store.mayReach(config, plain, null, listOf(remote.peer))
        if (!byName && !store.mayReach(config, remote.address, null)) {
            return PeerReplies.refuse(HttpStatusCode.Forbidden, "the target is outside this peer's sendTo")
        }
        val wait = rate.take(config.name, limits.of(config.name))
        if (wait is SendAllowance.Wait) {
            return PeerReplies.refuse(HttpStatusCode.TooManyRequests, "over the send rate", wait.seconds)
        }
        return answered(config, remote, sending, tailnet.send(remote.machine, posted(config.name, remote.to, sending)))
    }

    /** The other machine's [reply] as this send's answer, and kept as its outcome. A repeat of a send that may have
     *  arrived is kept only when it went: until then the first send's record says what is known. */
    private fun answered(
        config: PeerConfig,
        remote: PeerDestination.Machine,
        sending: Sending,
        reply: TailnetPeerReply,
    ): PeerAnswer {
        val repeat = sending.turn == IdTurn.Unconfirmed
        val answer = when (reply) {
            is TailnetPeerReply.Unavailable ->
                PeerReplies.unavailable(HttpStatusCode.fromValue(reply.status), reply.reason)
            is TailnetPeerReply.Answered ->
                if (repeat && reply.status == HttpStatus.BAD_REQUEST) {
                    notRepeated(config.name, remote.machine, sending.request.id.orEmpty())
                } else {
                    PeerAnswer(HttpStatusCode.fromValue(reply.status), reply.body)
                }
        }
        val went = answer.status.value in HttpStatus.OK..HttpStatus.MAX_SUCCESS
        if (went || !repeat) recordRemote(config, remote, sending, answer, mayHaveArrived(reply))
        return answer
    }

    /** A repeat's shape was read here before it went, so a machine that calls it malformed runs a Splice that knows no
     *  repeats. That machine would take the message as a new one, so it is not sent there. */
    private fun notRepeated(from: String, machine: String, id: String): PeerAnswer {
        val known = JsonScalars.str(parts.mail?.sent(from, id), "reason")
        return PeerReplies.refuse(
            HttpStatusCode.Conflict,
            "the last send under this id may have reached its target ($known), and $machine runs an older Splice " +
                "that can't tell a repeat from a new message, so it was not sent again; look it up with " +
                "`splice peer status --as $from $id`, or send under a new id",
        )
    }

    /** Whether a send that was not taken may still have reached its session. */
    private fun mayHaveArrived(reply: TailnetPeerReply): Boolean = when (reply) {
        is TailnetPeerReply.Answered -> reply.status >= HttpStatus.INTERNAL_SERVER_ERROR
        is TailnetPeerReply.Unavailable -> reply.sent
    }

    /** What the other machine is posted. When an earlier send under the id may have arrived, the whole message is under
     *  `unconfirmed`: that machine forgets its ids when its daemon restarts, and this one's outbox does not. An older
     *  Splice finds no `to` or `text` in it and refuses it, where it would deliver a message it may have had before. */
    private fun posted(from: String, to: String, sending: Sending): JsonObject = buildJsonObject {
        put("from", from)
        val message = message(to, sending)
        if (sending.turn == IdTurn.Unconfirmed) {
            put("unconfirmed", message)
        } else {
            message.forEach { (key, value) -> put(key, value) }
        }
    }

    /** The pin goes along, since only the other machine sees which process its target is. */
    private fun message(to: String, sending: Sending): JsonObject = buildJsonObject {
        put("to", to)
        put("text", sending.text)
        sending.request.id?.let { put("id", it) }
        sending.request.pin?.let { pin ->
            put("pid", pin.pid)
            pin.procStart?.let { put("procStart", it) }
        }
    }

    /** The other machine's answer kept in this peer's sent mail, as a local send's is: its id, the address it went to
     *  and the session there, and how far it got. One that was not taken but [mayHaveArrived] is kept as failed, so the
     *  id's next send says so. */
    private fun recordRemote(
        config: PeerConfig,
        remote: PeerDestination.Machine,
        sending: Sending,
        answer: PeerAnswer,
        mayHaveArrived: Boolean,
    ) {
        val mail = parts.mail ?: return
        val body = answer.body
        val reason = JsonScalars.str(body, "reason") ?: JsonScalars.str(body, "error") ?: "HTTP ${answer.status.value}"
        val msgId = JsonScalars.str(body, "msgId") ?: sending.request.id
        val outcome = when {
            answer.status.value in HttpStatus.OK..HttpStatus.MAX_SUCCESS -> SendOutcome.Submitted(
                msgId.orEmpty(),
                PeerSubmission.entries.firstOrNull { it.wire == JsonScalars.str(body, "status") }
                    ?: PeerSubmission.ACCEPTED,
            )
            mayHaveArrived -> SendOutcome.Failed(reason)
            else -> SendOutcome.Refused(answer.status.value, reason)
        }
        val sessionId = JsonScalars.str(body["to"] as? JsonObject, "sessionId")
        val target = SessionRecord(
            sessionId,
            remote.address,
            SessionStatus(),
            SessionRoute.Unknown,
            SessionAvailability.LIVE,
            SessionProcess(null, null, null, null, null),
            SessionClient(null, null),
        )
        val bytes = sending.text.toByteArray(Charsets.UTF_8).size
        mail.recordSend(config.name, SentRecord(msgId, target, bytes, outcome, sending.request.digest, sending.to))
    }

    /** Scope, the pin and the id, then rate, then the helper: spec 3.3's order, after the target resolved. */
    private suspend fun deliver(
        principal: PeerPrincipal,
        target: SessionRecord,
        sending: Sending,
        resolution: HarnessPeerResolution,
    ): PeerAnswer {
        val snap = parts.routingSnapshot()
        val config = snap.resolve(principal) ?: return unauthorized()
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
        parts.mail?.recordSend(config.name, SentRecord(msgId, target, bytes, outcome, request.digest, sending.to))
        parts.deliverToDesktop(outcome, target, message.sender, sending.text)
        return PeerReplies.delivered(outcome, target)
    }
}
