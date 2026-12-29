// NEW: Oct 19, 2026, moved verbatim out of PeersMount.kt by concern (ConcentrationLawTest): the peer-key routes of
// docs/specs/peer-messaging.md 3.3, which read one peer's journal. The send moved to PeerSendRoute.kt on Oct 27, 2026.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars
import splice.http.JsonBody
import splice.sessions.peer.store.PeerPrincipal

// why: spec 3.3, a page of the inbox: 50 by default, at most 200, so one read stays a few hundred KB at most.
private const val DEFAULT_INBOX_LIMIT = 50

// why: spec 3.3, 200 records of at most 32 KiB text each is the most one inbox read may return.
private const val MAX_INBOX_LIMIT = 200

private val INBOX_KINDS = setOf("message", "receipt", "webhook", "codex")

/** A valid inbox query (spec 3.3). */
private data class InboxQuery(val after: Long, val limit: Int, val kinds: Set<String>, val unreadOnly: Boolean = false)

/** The peer-key read routes (spec 3.3). The principal decides whose journal; no route takes a peer name. */
public class PeerSelfRoutes(private val parts: PeerParts) {
    private val jsonBody = JsonBody()
    internal val progress = PeerProgressRoutes(parts)

    public suspend fun update(call: ApplicationCall, principal: PeerPrincipal) {
        progress.post(principal, jsonBody.parse(call)).send(call)
    }

    public suspend fun updates(call: ApplicationCall, principal: PeerPrincipal) {
        progress.read(principal, call.request.queryParameters["task"]).send(call)
    }

    /** GET /api/peers/self/inbox?after&limit&kinds. */
    public suspend fun inbox(call: ApplicationCall, principal: PeerPrincipal) {
        val stale = authorized(principal)
        if (stale != null) {
            stale.send(call)
            return
        }
        val query = inboxQuery(call)
        val mail = parts.mail
        val answer = when {
            query == null -> PeerReplies.refuse(
                HttpStatusCode.BadRequest,
                "after is a seq, limit 1 to $MAX_INBOX_LIMIT, and kinds of message, receipt, webhook and codex",
            )
            mail == null -> PeerReplies.refuse(HttpStatusCode.ServiceUnavailable, PEER_MAIL_UNWIRED)
            else -> {
                val effectiveAfter = if (query.unreadOnly) {
                    maxOf(query.after, mail.readCursor(principal.name))
                } else {
                    query.after
                }
                val page = mail.inbox(principal.name, effectiveAfter, query.limit, query.kinds)
                PeerReplies.ok(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("items", JsonArray(page.items))
                        put("next", page.next)
                        put("unread", page.unread)
                        put("read", page.read)
                    },
                )
            }
        }
        answer.send(call)
    }

    /** POST /api/peers/self/inbox/ack {"through": seq}. */
    public suspend fun ack(call: ApplicationCall, principal: PeerPrincipal) {
        val through = JsonScalars.long(jsonBody.parse(call), "through")?.takeIf { it >= 0 }
        acked(principal, through).send(call)
    }

    /** The journal is found by name, so the principal is checked once the body has come: a peer registered under the
     *  name meanwhile keeps its mail unread. The cursor moves before the writers of a Project chat's mail are told,
     *  which can wait for a helper, and only the mail this ack moved it past is told of. */
    private suspend fun acked(principal: PeerPrincipal, through: Long?): PeerAnswer {
        authorized(principal)?.let { return it }
        if (through == null) {
            return PeerReplies.refuse(HttpStatusCode.BadRequest, "body must be {\"through\": <seq>}")
        }
        val mail = parts.mail ?: return PeerReplies.refuse(HttpStatusCode.ServiceUnavailable, PEER_MAIL_UNWIRED)
        val range = mail.ack(principal.name, through)
        if (principal.name.startsWith("dp-")) {
            parts.desktopDelivery?.acknowledge(principal.name, range.after, range.through)
        }
        return PeerReplies.ok(HttpStatusCode.OK, buildJsonObject { put("read", range.through) })
    }

    /** GET /api/peers/self/sent/{msgId}: the send's outcome and the receipt that came back for it, if one did. A
     *  caller's id is the msg_id its send carried, so the same call looks a send up by it. */
    public suspend fun sent(call: ApplicationCall, principal: PeerPrincipal) {
        status(principal, call.parameters["msgId"].orEmpty()).send(call)
    }

    internal fun status(principal: PeerPrincipal, msgId: String): PeerAnswer {
        authorized(principal)?.let { return it }
        val mail = parts.mail
        val record = mail?.sent(principal.name, msgId)
        return when {
            mail == null -> PeerReplies.refuse(HttpStatusCode.ServiceUnavailable, PEER_MAIL_UNWIRED)
            record == null -> PeerReplies.refuse(HttpStatusCode.NotFound, "this peer sent no message with that id")
            else -> PeerReplies.ok(HttpStatusCode.OK, withDesktopReceipt(principal.name, msgId, record))
        }
    }

    /** A Project chat got [id] when its command started, or when the chat itself acknowledged it: the receipt says
     *  which. */
    private fun withDesktopReceipt(sender: String, id: String, record: JsonObject): JsonObject {
        val target = record["to"] as? JsonObject
        val peer = JsonScalars.str(target, "name")?.takeIf { it.startsWith("dp-") } ?: return record
        if (JsonScalars.str(record, "status") !in setOf("accepted", "queued")) return record
        val started = parts.desktopDelivery?.confirmedAt(peer, id, sender)
        val at = started
            ?: parts.mail?.acknowledged(peer)?.lastOrNull { it.id == id && it.from == sender }?.at
            ?: return record
        return buildJsonObject {
            record.forEach { (key, value) -> put(key, value) }
            put("status", "delivered")
            put("reason", JsonNull)
            putJsonObject("receipt") {
                put("status", "delivered")
                put("source", if (started != null) "desktop" else "inbox")
                put("at", at)
            }
        }
    }

    private fun authorized(principal: PeerPrincipal): PeerAnswer? =
        if (parts.store.get(principal) == null) {
            PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized")
        } else {
            null
        }

    private fun inboxQuery(call: ApplicationCall): InboxQuery? {
        val query = call.request.queryParameters
        val after = bounded(query["after"], 0L, 0L..Long.MAX_VALUE)
        val limit = bounded(query["limit"], DEFAULT_INBOX_LIMIT.toLong(), 1L..MAX_INBOX_LIMIT.toLong())
        val kinds = query["kinds"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: INBOX_KINDS
        val unreadOnly = query["unread"] == "true" || query["unread"] == "1"
        val known = kinds.isNotEmpty() && INBOX_KINDS.containsAll(kinds)
        return if (after == null || limit == null) {
            null
        } else {
            InboxQuery(after, limit.toInt(), kinds, unreadOnly).takeIf { known }
        }
    }

    /** [absent] when the parameter is missing; null when it is there but not a whole number in [range]. */
    private fun bounded(text: String?, absent: Long, range: LongRange): Long? =
        if (text == null) absent else text.toLongOrNull()?.takeIf { it in range }
}
