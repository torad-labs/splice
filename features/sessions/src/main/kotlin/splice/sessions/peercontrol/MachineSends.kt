// NEW: Dec 29, 2026, moved out of PeerSendRoute.kt: one send of a peer posted to another machine of the tailnet, the
// other machine's answer as this send's own, and what is kept of it in the peer's sent mail (docs/peers.md, "Message a
// session on another machine"). The route has met the peer's scope and rate before it comes here.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import splice.share.client.PeerDestination
import splice.share.client.TailnetPeerReply

internal class MachineSends(private val parts: PeerParts, private val tailnet: TailnetPeerSends) {

    /** Posts [sending] of the peer [config] to [remote]; the other machine's answer. */
    suspend fun send(config: PeerConfig, remote: PeerDestination.Machine, sending: Sending): PeerAnswer =
        answered(config, remote, sending, tailnet.send(remote.machine, posted(config.name, remote.to, sending)))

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
}
