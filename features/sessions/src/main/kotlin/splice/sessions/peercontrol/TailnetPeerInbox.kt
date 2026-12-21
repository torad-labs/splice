// NEW: peers on the tailnet (docs/peers.md, "Message a session on another machine"; docs/specs/door-network.md, "7.
// Peers on the tailnet", Dec 21, 2026). Peer messaging as the share listener reaches it: a message from a session on
// another machine of this machine's Tailscale owner, delivered to a session here exactly as a local send is (the same
// target resolution and the same drivers, never seatd's messaging), and the list of sessions such a caller may
// address. The listener has admitted the caller and names its machine as Tailscale does; the `from` a body carries is
// that machine's claim about which of its processes sent, so the session here sees `<from>@<machine>`, or
// `shell@<machine>` when it names none. The trust boundary is a process of the same Tailscale owner on that machine,
// as the local one is the Unix user. The frame names no reply socket: the session replies with
// `splice peer send <from>@<machine>`.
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
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.share.server.SharePeerAnswer
import splice.share.server.SharePeers

/** The sessions here a machine of this machine's owner may message, and its messages delivered to them. */
public class TailnetPeerInbox(
    private val parts: PeerParts,
    private val drivers: HarnessPeerDrivers,
    private val manage: PeerManagementRoutes,
    /** The send rate, per sender `<from>@<machine>`, at a peer's default limit. */
    private val rate: PeerSendRate = PeerSendRate(),
) : SharePeers {
    private val peerName = Regex(PEER_NAME_PATTERN)
    private val idLocks = Array(REMOTE_ID_LOCKS) { Mutex() }
    private val lock = Any()
    private val answered = LinkedHashMap<String, Answered>()

    /** A send under a caller's id that went: its text's digest, its target, and what it was answered. */
    private data class Answered(val digest: String, val to: String, val answer: PeerAnswer)

    override suspend fun send(machine: String, body: JsonObject?): SharePeerAnswer = shared(received(machine, body))

    /** Only what a caller may address a session by, and whether it is up: never a socket, key, pid or webhook. */
    override suspend fun list(machine: String): SharePeerAnswer {
        val peers = manage.entries(sweep = false).map { entry ->
            buildJsonObject { LISTED_FIELDS.forEach { key -> entry[key]?.let { put(key, it) } } }
        }
        return SharePeerAnswer(HttpStatus.OK, buildJsonObject { put("peers", JsonArray(peers)) })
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
                "from is the sending peer's name: a lowercase letter, then 1 to 31 of a-z, 0-9 or -",
            )
            else -> PeerReplies.textRefusal(text) ?: checked(sender, to, text, body)
        }
    }

    /** Who the session here is told sent it: `<from>@<machine>`, or `shell@<machine>` when [body] names no sender;
     *  null when its `from` is not a peer name. */
    private fun senderOf(machine: String, body: JsonObject?): String? {
        if (body?.get("from") == null) return "$SHELL_SENDER@$machine"
        val from = PeerReplies.string(body, "from") ?: return null
        return "$from@$machine".takeIf { peerName.matches(from) }
    }

    /** The id read, then met: a repeat of a send that went answers it again, and another message under the same id is
     *  refused. Sends under one id wait on one lock, so of those that arrive together only the first goes. */
    private suspend fun checked(sender: String, to: String, text: String, body: JsonObject): PeerAnswer {
        val request = PeerSendRequests.of(body, text)
        request.refusal(body)?.let { return PeerReplies.refuse(HttpStatusCode.BadRequest, it) }
        val id = request.id ?: return delivered(sender, to, text, request)
        val key = "$sender\n$id"
        return idLocks[key.hashCode().mod(REMOTE_ID_LOCKS)].withLock {
            val kept = synchronized(lock) { answered[key] }
            when {
                kept == null -> delivered(sender, to, text, request).also { answer -> keep(key, request, to, answer) }
                kept.digest != request.digest || kept.to != to ->
                    PeerReplies.refuse(HttpStatusCode.Conflict, "another message was sent under this id")
                else -> kept.answer.copy(
                    status = HttpStatusCode.OK,
                    body = JsonObject(kept.answer.body + ("repeat" to JsonPrimitive(true))),
                )
            }
        }
    }

    private fun keep(key: String, request: PeerSendRequest, to: String, answer: PeerAnswer) {
        if (answer.status.value !in HttpStatus.OK..HttpStatus.MAX_SUCCESS) return
        synchronized(lock) {
            answered[key] = Answered(request.digest, to, answer)
            if (answered.size > REMOTE_IDS_KEPT) answered.remove(answered.keys.first())
        }
    }

    /** The target resolved as a local send resolves it, the pin met, the rate taken, and the message handed to the
     *  same driver a local send uses, as from [sender], which has no inbox here. */
    private suspend fun delivered(sender: String, to: String, text: String, request: PeerSendRequest): PeerAnswer {
        val resolution = drivers.resolve(to)
        val target = when (val resolved = resolution.target) {
            is PeerTarget.One -> resolved.record
            is PeerTarget.None, is PeerTarget.Ambiguous, is PeerTarget.NotRunning, is PeerTarget.NoSocket,
            is PeerTarget.SharedSocket,
            -> return PeerReplies.unresolved(resolved)
        }
        PeerSendRequests.targetRefusal(target, request, IdTurn.Fresh)?.let {
            return PeerReplies.refuse(HttpStatusCode.Conflict, it)
        }
        val wait = rate.take(sender)
        if (wait is SendAllowance.Wait) {
            return PeerReplies.refuse(HttpStatusCode.TooManyRequests, "over the send rate", wait.seconds)
        }
        val from = PeerSender(socket = "", name = sender, inbox = false)
        val outcome = drivers.deliver(HarnessPeerMessage(target, text, from, request.id, resolution.local))
        val word = when (outcome) {
            is SendOutcome.Submitted -> outcome.submission.wire
            is SendOutcome.Refused -> "refused"
            is SendOutcome.Failed -> "failed"
        }
        parts.log(
            "[peers] a message from ${LogSafe.str(sender)} on the tailnet to " +
                "${LogSafe.str(target.name ?: target.sessionId.orEmpty())}: ${LogSafe.str(word)}\n",
        )
        return PeerReplies.delivered(outcome, target)
    }

    private fun shared(answer: PeerAnswer): SharePeerAnswer =
        SharePeerAnswer(answer.status.value, answer.body, answer.retryAfter)
}

// why: the sender a session sees for a message from a machine's shell, with no registered peer behind it.
private const val SHELL_SENDER = "shell"

// why: the fields a caller on another machine may read of a session here; anything else (sockets, keys, pids,
// webhooks, scopes) stays on this machine.
private val LISTED_FIELDS = listOf("name", "displayName", "seat", "alive", "transport")

// why: as the local route's, a fixed number of locks picked by sender and id, so memory is the same however many ids.
private const val REMOTE_ID_LOCKS = 64

// why: the sends under an id one person's machines make in a while; an older one is forgotten first, and a repeat
// after that goes again, which a receiver that keeps ids still shows once.
private const val REMOTE_IDS_KEPT = 256
