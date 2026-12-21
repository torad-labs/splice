// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 3): the /api/peers routes. The management routes register, list,
// revoke and rotate peers and set their webhooks, behind the management key. The /api/peers/self routes act as one
// peer, behind that peer's own key (Door.PEER): they send under its name, and read and acknowledge its journal.
// Nothing a request carries names the sender: it is the principal the key opened, and the socket its helper runs on.
//
// Dec 21, 2026 (docs/peers.md, "Message a session on another machine"): the same routes, reached from the share
// listener, take a message from a machine of this machine's Tailscale owner (TailnetPeerInbox), and a send to
// `<peer>@<machine>` goes to that machine's share listener (PeerSendRoute, TailnetPeerSends).
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): the lists show the sessions on the owner's other
// machines as if local (TailnetPeerRows), a plain name nothing here answers to is sent there, and `POST
// /api/peers/locate` tells a shell's `splice peer send` where a plain name is.
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): the share listener's GET /peers also
// lists this machine's plain Claude Code sessions (TailnetSessionRows), and such a session on another machine is sent
// to by its session id and shows its senders by their session names.
package splice.app.control.peer

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.app.peer.PeerMcpLaunch
import splice.app.peer.StdioMgmtKey
import splice.core.harness.HarnessCatalog
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.http.JsonReply
import splice.launch.LaunchRecipe
import splice.launch.recipe.LaunchCaller
import splice.sessions.note.PeerTarget
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.share.client.RemotePeer
import splice.share.server.SharePeers

internal const val PEER_NAME_PARAM = "name"
internal const val NO_PEER = "no peer has that name"
internal const val PEER_MAIL_UNWIRED = "peer messaging is not available in this build"
internal const val HELPER_NOT_RUNNING = "this peer's helper is not running"

// why: the status a send that never reached its target answers with, here and from another machine, which a sender
// reads to record the send as failed rather than refused.
internal const val UNAVAILABLE_STATUS = "unavailable"

// why: spec 1.1 and 3.4, the text cap after defusing; a route refuses a longer raw text with 413 before it is built.
// The same for a send from here and one from another machine.
private const val SEND_TEXT_MAX_BYTES = 32_768

/** Shared view of the peer store and the optional local services. */
internal data class PeerParts(
    val store: PeerStore,
    val registry: SessionSource,
    val outbox: PeerOutbox?,
    val services: PeerServiceSource,
    val log: LogSink,
    private val catalog: HarnessCatalog? = null,
    val seatd: SeatdPeerBridge? = null,
) {
    fun registeredSeat(snapshot: PeerSnapshot, peer: PeerConfig, seats: List<SeatdSeat>): SeatdSeat? =
        seatd?.matchSeat(
            seats,
            peer.name,
            snapshot.nativeOwners[peer.name]?.pid,
            peer.sessionId,
            snapshot.labels[peer.name]?.seat,
        )

    val harnesses: HarnessCatalog get() = catalog ?: services.services().harnesses
    val helpers: PeerHelpers? get() = services.services().helpers
    val mail: PeerMail? get() = services.services().mail
}

internal class PeersMount(
    parts: PeerParts,
    private val guard: ControlGuard,
    policies: splice.control.mcp.McpPolicyLookup? = null,
    /** Where a send to `<peer>@<machine>` goes: the other machine's share listener; tests name a stand-in. */
    tailnet: TailnetPeerSends = ShareTailnetSends(parts),
) {
    private val rate = PeerSendRate()
    private val limits = PeerLimits(parts.store)
    private val sending = PeerSendRoute(parts, rate, limits, tailnet)
    private val manage = PeerManagementRoutes(parts, rate, limits, sending.rows)
    private val registration = PeerRegisterRoute(parts)
    private val webhooks = PeerWebhookRoutes(parts)
    private val self = PeerSelfRoutes(parts)
    private val standIns = TailnetStandIns(parts, tailnet, sending.rows)
    private val tailnetInbox = TailnetPeerInbox(parts, sending.drivers, manage, tailnet, sending.rows, standIns)
    private val standInPlaces = parts.services.services().standIns
    private val limit = PeerLimitRoute(parts, limits)
    private val codex = PeerCodexRoutes(parts)
    private val tools = PeerMcpTools(parts, sending, self, policies)
    private val relay = PeerMcpRelay(parts.store.root.parent, StdioMgmtKey(guard::mintKey))

    /** Peer messaging as the share listener reaches it: messages from this machine's owner's other machines. */
    val sharePeers: SharePeers get() = tailnetInbox

    /** Starts keeping the stand-ins for the sessions on the owner's other machines, in the daemon's scope; nothing
     *  with `[share]` off. */
    fun startStandIns() {
        val places = standInPlaces ?: return
        places.scope.launch { standIns.run(places) }
    }

    suspend fun launched(caller: LaunchCaller, recipe: LaunchRecipe): LaunchRecipe {
        if (!subscribe(caller)) return recipe
        return recipe.copy(argv = PeerMcpLaunch(EnvReader(System::getenv)).inFront(recipe.argv))
    }

    private suspend fun subscribe(caller: LaunchCaller): Boolean {
        val pid = caller.launch?.toLongOrNull() ?: return false
        val cwd = caller.cwd ?: return false
        return registration.subscribeClaude(pid, cwd)
    }

    fun register(route: Route) {
        route.post("/api/peers") { guard.guarded(call) { registration.register(call) } }
        route.post("/api/peers/codex") { guard.guarded(call) { codex.attach(call) } }
        route.delete("/api/peers/codex/{thread}") { guard.guarded(call) { manage.detachCodex(call) } }
        route.get("/api/peers") { guard.guarded(call) { manage.list(call) } }
        route.post("/api/peers/prune") { guard.guarded(call) { manage.prune(call) } }
        route.post("/api/peers/locate") { guard.guarded(call) { sending.locate(call) } }
        route.delete("/api/peers/{name}") { guard.guarded(call) { manage.revoke(call) } }
        route.post("/api/peers/{name}/rotate") { guard.guarded(call) { manage.rotate(call) } }
        route.put("/api/peers/{name}/limit") { guard.guarded(call) { limit.set(call) } }
        route.put("/api/peers/{name}/webhook") { guard.guarded(call) { webhooks.set(call) } }
        route.delete("/api/peers/{name}/webhook") { guard.guarded(call) { webhooks.clear(call) } }
        route.post("/api/peers/{name}/webhook/test") { guard.guarded(call) { webhooks.test(call) } }
        route.post("/api/peers/self/send") { guard.peer.guarded(call) { peer -> sending.send(call, peer) } }
        route.get("/api/peers/self/inbox") { guard.peer.guarded(call) { peer -> self.inbox(call, peer) } }
        route.post("/api/peers/self/inbox/ack") { guard.peer.guarded(call) { peer -> self.ack(call, peer) } }
        route.get("/api/peers/self/sent/{msgId}") { guard.peer.guarded(call) { peer -> self.sent(call, peer) } }
        route.get("/api/peer/list") { guard.guarded(call) { manage.list(call) } }
        route.post("/api/peer/send") { guard.peer.guarded(call) { peer -> sending.send(call, peer) } }
        route.get("/api/peer/status/{msgId}") { guard.peer.guarded(call) { peer -> self.sent(call, peer) } }
        route.post(PEER_MCP_ENDPOINT) { guard.peer.guarded(call) { peer -> tools.post(call, peer) } }
        route.post(PEER_MCP_RELAY_ENDPOINT) { guard.guarded(call, Door.MANAGEMENT_KEY) { relay.answer(call) } }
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
        val addresses = found.map { peer -> if ((repeated[peer.address] ?: 0) > 1) peer.idAddress else peer.address }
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
            put("status", status)
            putJsonObject("to") {
                put("name", name)
                put("sessionId", sessionId)
            }
            if (repeat) put("repeat", true)
        }
}
