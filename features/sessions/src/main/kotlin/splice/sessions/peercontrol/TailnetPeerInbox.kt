// NEW: peers on the tailnet (docs/peers.md, "Message a session on another machine"; docs/specs/door-network.md, "7.
// Peers on the tailnet", Dec 21, 2026). Peer messaging as the share listener reaches it: a message from a session on
// another machine of this machine's Tailscale owner, delivered to a session here exactly as a local send is (the same
// target resolution and the same drivers, never seatd's messaging), and the list of sessions such a caller may
// address. The listener has admitted the caller and names its machine as Tailscale does; the `from` a body carries is
// that machine's claim about which of its processes sent, so the session here sees `<from>@<machine>`, or
// `shell@<machine>` when it names none. The trust boundary is a process of the same Tailscale owner on that machine,
// as the local one is the Unix user. The frame names no reply socket: the session replies with
// `splice peer send <from>@<machine>`.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 7): the session
// here sees a named sender by its plain name, as if it ran here, and as `<from>@<machine>` only when a session here
// answers to that name too; a shell stays `shell@<machine>`. The sender goes into the directory of the owner's other
// machines at once, so a reply by the name it was shown goes back to it. The rate and the ids still count it by its
// whole address.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 8, addendum of
// Dec 21, 2026): the list also holds this machine's plain Claude Code sessions (TailnetSessionRows). A message from
// such a session on another machine carries `from`, its session name, with `fromSession`, its session id: the name
// need be no peer name then (an envelope attribute must carry it as written), and the id must be one. It is shown by
// that name (or `<name>@<machine>` on a collision), listed by its id at once, so a reply by name or through its
// stand-in reaches that one session, and its rate and ids are counted by its id.
//
// Jan 2, 2027: the share listener is removed, so nothing brings such a message in on this build. The delivery stays
// behind SharePeers for whatever carries one from another machine next.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.topology.PEER_NAME_PATTERN
import splice.core.util.LogSafe
import splice.core.wire.HttpStatus
import splice.sessions.note.PeerTarget
import splice.sessions.note.PeerWire
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord
import splice.share.client.RemotePeer
import splice.share.client.SessionNames
import splice.share.server.SharePeerAnswer
import splice.share.server.SharePeers
import java.util.UUID

/** The sessions here a machine of this machine's owner may message, and its messages delivered to them. */
public class TailnetPeerInbox(
    private val parts: PeerParts,
    private val drivers: HarnessPeerDrivers,
    private val manage: PeerManagementRoutes,
    /** The directory of the owner's other machines, told of each sender as its message arrives. */
    private val tailnet: TailnetPeerSends,
    /** The names the lists show the owner's other machines' sessions by, which a sender is shown by too. */
    private val rows: TailnetPeerRows,
    /** The stand-in whose socket a sender's message names as its `from`, so a native reply goes back. */
    private val standIns: TailnetStandIns,
    /** The send rate, per sender `<from>@<machine>`, at a peer's default limit. */
    private val rate: PeerSendRate = PeerSendRate(),
) : SharePeers {
    private val peerName = Regex(PEER_NAME_PATTERN)
    private val sessions = SessionNames()
    private val sessionRows = TailnetSessionRows(parts.registry)
    private val idLocks = Array(REMOTE_ID_LOCKS) { Mutex() }
    private val lock = Any()
    private val answered = LinkedHashMap<String, Answered>()

    /** A send under a caller's id that went, or that failed part way and may have arrived: its text's digest, its
     *  target, and what it was answered. */
    private data class Answered(val digest: String, val to: String, val answer: PeerAnswer) {
        val went: Boolean get() = answer.status.value in HttpStatus.OK..HttpStatus.MAX_SUCCESS
        val mayHaveArrived: Boolean get() = answer.status == HttpStatusCode.BadGateway

        fun sameSend(request: PeerSendRequest, target: String): Boolean = digest == request.digest && to == target
    }

    /** Who sent: the peer [name] its machine claims (null for a shell), or a plain session's name with its
     *  [sessionId], and that [machine], as Tailscale names it. */
    private data class Sender(val name: String?, val machine: String, val sessionId: String? = null) {
        /** The whole address a session here is shown when no plain name will do. */
        val address: String get() = "${name ?: SHELL_SENDER}@$machine"

        /** The sender as the directory of the owner's other machines lists it; null for a shell. */
        val peer: RemotePeer? get() = name?.let { RemotePeer(it, machine, sessionId = sessionId) }

        /** What the rate and the ids count the sender by: its whole address, or a plain session's id there. */
        val key: String get() = peer?.key ?: address
    }

    /** A message that its sender may have sent before is under `unconfirmed`, and otherwise as any other. */
    override suspend fun send(machine: String, body: JsonObject?): SharePeerAnswer {
        val repeat = body?.get(REPEAT_FIELD) as? JsonObject ?: return shared(received(machine, body))
        return shared(received(machine, JsonObject(repeat + body)))
    }

    /** Only what a caller may address a session by, and whether it is up: never a socket, key, pid or webhook. The
     *  peers and seats, then each plain Claude Code session none of them stands for, by its name and session id. */
    override suspend fun list(machine: String): SharePeerAnswer {
        val entries = manage.entries(sweep = false)
        val peers = entries.map { entry ->
            buildJsonObject { LISTED_FIELDS.forEach { key -> entry[key]?.let { put(key, it) } } }
        }
        val all = peers + sessionRows.rows(entries)
        return SharePeerAnswer(HttpStatus.OK, buildJsonObject { put("peers", JsonArray(all)) })
    }

    private suspend fun received(machine: String, body: JsonObject?): PeerAnswer {
        val to = PeerReplies.string(body, "to")?.trim()?.takeIf { it.isNotEmpty() }
        val text = PeerReplies.string(body, "text")
        val sender = senderOf(machine, body)
        return when {
            body == null || to == null || text == null ->
                PeerReplies.refuse(HttpStatusCode.BadRequest, "body must be {\"to\": …, \"text\": …}")
            sender == null -> PeerReplies.refuse(
                HttpStatusCode.BadRequest,
                "from is the sending peer's name: a lowercase letter, then 1 to 31 of a-z, 0-9 or -; or, beside " +
                    "fromSession, the sending session's id, that session's name: at most 128 characters, with no " +
                    "quote, <, >, @ or control character",
            )
            else -> PeerReplies.textRefusal(text) ?: checked(sender, to, text, body)
        }
    }

    /** Who sent: the peer its machine names, a plain session by its name and id, or that machine's shell when
     *  [body] names no sender; null when its `from` is not a peer name, or, beside a `fromSession`, not a name that
     *  may be shown, or that `fromSession` is not a session id. */
    private fun senderOf(machine: String, body: JsonObject?): Sender? {
        val claimed = body ?: return Sender(null, machine)
        val from = PeerReplies.string(claimed, "from")
        return when {
            claimed["from"] == null && claimed["fromSession"] == null -> Sender(null, machine)
            from == null -> null
            claimed["fromSession"] == null -> Sender(from, machine).takeIf { peerName.matches(from) }
            else -> sessionSender(machine, from, PeerReplies.string(claimed, "fromSession"))
        }
    }

    /** A plain session on [machine] by its name [from] and its id [session]: null when the id is none, or the name
     *  is one an envelope attribute cannot carry as written or that may not be shown. */
    private fun sessionSender(machine: String, from: String, session: String?): Sender? {
        val id = session?.takeIf(sessions::id) ?: return null
        return Sender(from, machine, id).takeIf { sessions.safe(from) && PeerWire.attributeSafe(from) }
    }

    /** The name the session here is told sent it: the name the lists show it by, which is its plain name unless a
     *  session here, or on another machine, has that name too; then, and for a shell, its whole address. */
    private suspend fun shown(sender: Sender): String {
        val peer = sender.peer ?: return sender.address
        val listed = rows.listed(rows.localNames(emptyList())).firstOrNull { it.peer.key == peer.key }
        if (listed != null) return listed.label
        return if (drivers.resolve(peer.name).target is PeerTarget.None) peer.name else sender.address
    }

    /** Who the frame is from: [shown], at the socket of its stand-in here when there is one (so a native reply goes
     *  back over the tailnet), else with no inbox here, as a shell's message is. */
    private suspend fun from(sender: Sender): PeerSender {
        val shown = shown(sender)
        val socket = sender.peer?.let { peer -> standIns.socketOf(peer, shown) }
        return if (socket == null) PeerSender(socket = "", name = shown, inbox = false) else PeerSender(socket, shown)
    }

    /** The id read, then met: a repeat of a send that went answers it again, one of a send that may have arrived goes
     *  only to a receiver that keeps ids, and another message under the same id is refused. A send this daemon does not
     *  know may have arrived too, when the machine that sent it says so. Sends under one id wait on one lock, so of
     *  those that arrive together only the first goes. */
    private suspend fun checked(sender: Sender, to: String, text: String, body: JsonObject): PeerAnswer {
        val request = PeerSendRequests.of(body, text)
        request.refusal(body)?.let { return PeerReplies.refuse(HttpStatusCode.BadRequest, it) }
        sender.peer?.let(tailnet::heard)
        val id = request.id ?: return delivered(sender, to, text, request, IdTurn.Fresh)
        val key = "${sender.key}\n$id"
        return idLocks[key.hashCode().mod(REMOTE_ID_LOCKS)].withLock {
            val kept = synchronized(lock) { answered[key] }
            when {
                kept != null && !kept.sameSend(request, to) ->
                    PeerReplies.refuse(HttpStatusCode.Conflict, "another message was sent under this id")
                kept != null && kept.went -> kept.answer.copy(
                    status = HttpStatusCode.OK,
                    body = JsonObject(kept.answer.body + ("repeat" to JsonPrimitive(true))),
                )
                else -> delivered(sender, to, text, request, turn(kept, body))
                    .also { answer -> keep(key, Answered(request.digest, to, answer)) }
            }
        }
    }

    private fun turn(kept: Answered?, body: JsonObject): IdTurn =
        if (kept != null || body[REPEAT_FIELD] is JsonObject) IdTurn.Unconfirmed else IdTurn.Fresh

    private fun keep(key: String, sent: Answered) {
        if (!sent.went && !sent.mayHaveArrived) return
        synchronized(lock) {
            answered[key] = sent
            if (answered.size > REMOTE_IDS_KEPT) answered.remove(answered.keys.first())
        }
    }

    /** The target resolved as a local send resolves it, the pin and the id's [turn] met, the rate taken, and the
     *  message handed to the same driver a local send uses, as from [sender], which has no inbox here. */
    private suspend fun delivered(
        sender: Sender,
        to: String,
        text: String,
        request: PeerSendRequest,
        turn: IdTurn,
    ): PeerAnswer {
        val resolution = drivers.resolve(to)
        val target = when (val resolved = resolution.target) {
            is PeerTarget.One -> resolved.record
            is PeerTarget.None, is PeerTarget.Ambiguous, is PeerTarget.NotRunning, is PeerTarget.NoSocket,
            is PeerTarget.SharedSocket,
            -> return PeerReplies.unresolved(resolved)
        }
        PeerSendRequests.targetRefusal(target, request, turn)?.let {
            return PeerReplies.refuse(HttpStatusCode.Conflict, it)
        }
        val wait = rate.take(sender.key)
        if (wait is SendAllowance.Wait) {
            return PeerReplies.refuse(HttpStatusCode.TooManyRequests, "over the send rate", wait.seconds)
        }
        val message = outgoing(sender, to, target, text, request.id)
        val outcome = drivers.deliver(message.copy(local = resolution.local))
        parts.deliverToDesktop(outcome, target, message.sender, text)
        val word = when (outcome) {
            is SendOutcome.Submitted -> outcome.submission.wire
            is SendOutcome.Refused -> "refused"
            is SendOutcome.Failed -> "failed"
        }
        parts.log(
            "[peers] a message from ${LogSafe.str(sender.address)} on the tailnet to " +
                "${LogSafe.str(target.name ?: target.sessionId.orEmpty())}: ${LogSafe.str(word)}\n",
        )
        return PeerReplies.delivered(outcome, target)
    }

    /** [text] as it goes to [target], under its sender's [id] or a new one. A sender with a stand-in here is told should
     *  the message be lost, so the stand-in knows of it before it goes. */
    private suspend fun outgoing(
        sender: Sender,
        to: String,
        target: SessionRecord,
        text: String,
        id: String?,
    ): HarnessPeerMessage {
        val from = from(sender)
        val message = HarnessPeerMessage(target, text, from, id ?: UUID.randomUUID().toString())
        val peer = sender.peer
        if (peer != null && from.inbox) {
            standIns.carries(peer, CarriedMessage(message.id.orEmpty(), askedFor(to, target), text))
        }
        return message
    }

    /** The name the sender knows [target] by: what it asked for, or, when that was the session's id, the name the other
     *  machines list it by. */
    private fun askedFor(to: String, target: SessionRecord): String {
        val id = target.sessionId
        return if (id != null && id.startsWith(to)) sessions.shown(target.name, id) else to
    }

    private fun shared(answer: PeerAnswer): SharePeerAnswer =
        SharePeerAnswer(answer.status.value, answer.body, answer.retryAfter)
}

// The field a message that may have arrived before carries all but its sender under.
internal const val REPEAT_FIELD: String = "unconfirmed"

// why: the sender a session sees for a message from a machine's shell, with no registered peer behind it.
internal const val SHELL_SENDER: String = "shell"

// why: the fields a caller on another machine may read of a session here; anything else (sockets, keys, pids,
// webhooks, scopes) stays on this machine.
private val LISTED_FIELDS = listOf("name", "displayName", "seat", "alive", "transport")

// why: as the local route's, a fixed number of locks picked by sender and id, so memory is the same however many ids.
private const val REMOTE_ID_LOCKS = 64

// why: the sends under an id one person's machines make in a while; an older one is forgotten first. After that the
// sending machine's own outbox answers a repeat, or says that the send may have arrived.
private const val REMOTE_IDS_KEPT = 256
