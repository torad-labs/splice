// NEW: LAN share (docs/specs/door-network.md). The one listener splice opens beyond loopback, and only when
// `[share] enabled`: this machine's door on its LAN and tailnet, and nothing else. Another machine runs
// `splice remote add http://<box>` once, and its plain `claude` lists every model this machine serves, on the accounts
// signed in here.
//
//   GET  /                                  what this machine offers: its name, and no command of its own
//   GET  /door/launch, GET /door/v1/models,
//   POST /door/v1/...                       the door (door-network, ShareDoor): every model this machine serves,
//                                           picked by the model a request names
//   GET  /peers, POST /peers/send           peer messaging from this machine's owner's other machines (SharePeers,
//                                           door-network "7. Peers on the tailnet"), each caller checked by
//                                           TailnetOwnerCheck and answered in the peer routes' own JSON shape
//
// The per-command share (docs/specs/lan-share.md) is gone. Any other first path segment is a 404 in the Anthropic
// error shape, in words a person can act on: this machine no longer shares one command at an address of its own, its
// door serves every model it has, and the line to run on the other machine. Claude Code prints that message; a node's
// launch prints it before Claude Code starts. Every request passes LanAdmission first (a source on this machine's own
// networks, naming this machine in its Host), so a web page is refused before any of it.
package splice.share.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.server.HEAD_API_ROOT
import splice.core.server.HEAD_LAUNCH_ROUTE
import splice.core.server.ShareInfo
import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.ShareConfig
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.http.listen.HttpListenerThreads

public class ShareListener(
    private val share: ShareConfig,
    /** This machine's name, as its other machines are told it. */
    private val machine: String,
    /** Blocking work runs here: reading this machine's networks, which every admission does. */
    private val io: CoroutineDispatcher,
    private val log: LogSink,
    /** The door, answered under `/door`; null where this daemon runs none. */
    private val door: ShareDoor? = null,
    /** Peer messaging, answered under `/peers`; null where this daemon runs no peer routes. */
    private val peers: SharePeers? = null,
    /** Who a `/peers` caller is; null asks Tailscale itself (TailnetOwnerCheck). Tests name the caller here. */
    peerCallers: PeerCallers? = null,
) {
    private val admission = LanAdmission(machine, share.hostnames, HostPrefixes(log))
    private val callers: PeerCallers = peerCallers
        ?: TailnetOwnerCheck(admission, TailnetIdentity(TailscaleCli(EnvReader(System::getenv))))
    private val json = Json { encodeDefaults = true }
    private val doorMessages = listOf(HEAD_API_ROOT, DOOR_MESSAGES_SEGMENT)
    private val doorCount = doorMessages + DOOR_COUNT_SEGMENT
    private val doorModels = listOf(HEAD_API_ROOT, DOOR_MODELS_SEGMENT)

    @Volatile
    private var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    public fun start() {
        val server = embeddedServer(
            Netty,
            serverConfig { module { intercept(ApplicationCallPipeline.Call) { answer(call) } } },
        ) {
            HttpListenerThreads.configure(this)
            connector {
                host = SHARE_BIND_HOST
                port = share.port
            }
            shutdownGracePeriod = SHARE_STOP_GRACE_MS
        }
        server.start(wait = false)
        engine = server
        log("[share] offering this machine's door on :${share.port} to its LAN and tailnet\n")
    }

    public fun stop() {
        engine?.stop(SHARE_STOP_GRACE_MS, SHARE_STOP_TIMEOUT_MS)
        engine = null
    }

    private suspend fun answer(call: ApplicationCall) {
        val parts = call.request.path().split('/').filter(String::isNotEmpty)
        val refusal = withContext(io) { admissionRefusal(call) }
        if (refusal != null && parts.firstOrNull() == PEERS_SEGMENT) {
            return peerReply(call, peerError(HttpStatus.FORBIDDEN, refusal))
        }
        if (refusal != null) return ShareErrors.refuse(call, HttpStatus.FORBIDDEN, refusal)
        when (parts.firstOrNull()) {
            null -> directory(call)
            DOOR_SEGMENT -> atDoor(call, parts.drop(1))
            PEERS_SEGMENT -> atPeers(call, parts.drop(1))
            else -> ShareErrors.refuse(call, HttpStatus.NOT_FOUND, doorOnly(call))
        }
    }

    /** [rest], the path after `/peers`: the list (GET) or a send (POST to `send`), from a caller TailnetOwnerCheck
     *  admits, named by the machine Tailscale says it is. Every answer is in the peer routes' JSON shape. */
    private suspend fun atPeers(call: ApplicationCall, rest: List<String>) {
        val peers = peers ?: return peerReply(
            call,
            peerError(HttpStatus.NOT_FOUND, "$machine takes no peer messages: its daemon runs no peer routes"),
        )
        val method = call.request.httpMethod
        val sending = method == HttpMethod.Post && rest == listOf(PEERS_SEND_SEGMENT)
        val listing = method == HttpMethod.Get && rest.isEmpty()
        if (!sending && !listing) {
            return peerReply(call, peerError(HttpStatus.NOT_FOUND, "no such path among $machine's peer routes"))
        }
        val caller = withContext(io) { callers.caller(call.request.origin.remoteAddress) }
        val from = when (caller) {
            is PeerCaller.Refused -> return peerReply(call, peerError(HttpStatus.FORBIDDEN, caller.reason))
            is PeerCaller.Owner -> caller.machine
        }
        peerReply(call, if (sending) peerSend(call, peers, from) else peers.list(from))
    }

    /** A message's body read, at most [PEER_BODY_MAX_BYTES] of JSON, and handed to [peers] as from [from]. */
    private suspend fun peerSend(call: ApplicationCall, peers: SharePeers, from: String): SharePeerAnswer {
        if (!sentAsJson(
                call,
            )
        ) {
            return peerError(HttpStatus.BAD_REQUEST, "a peer message's body must be application/json")
        }
        val tooLarge =
            peerError(HttpStatus.CONTENT_TOO_LARGE, "a peer message's body is at most $PEER_BODY_MAX_BYTES bytes")
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > PEER_BODY_MAX_BYTES) return tooLarge
        val bytes = call.receiveChannel().readBuffer(PEER_BODY_MAX_BYTES + 1L).readByteArray()
        if (bytes.size > PEER_BODY_MAX_BYTES) return tooLarge
        return peers.send(from, JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, bytes.decodeToString()))
    }

    private fun peerError(status: Int, reason: String): SharePeerAnswer =
        SharePeerAnswer(status, buildJsonObject { put("error", reason) })

    private suspend fun peerReply(call: ApplicationCall, answer: SharePeerAnswer) {
        answer.retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
        call.respondText(answer.body.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(answer.status))
    }

    /** `GET /`: this machine's name, and the empty list of commands that a 0.6.4 node's `splice remote` reads to tell
     *  a door remote is ready. */
    private suspend fun directory(call: ApplicationCall) {
        val body = json.encodeToString(ShareInfo.serializer(), ShareInfo(machine, emptyList()))
        call.respondText(body, ContentType.Application.Json)
    }

    /** What another machine is told when it asks for one command at an address of its own: this machine shares its
     *  door alone, and the line that puts the other machine's `claude` on it. The add names the Host the request used,
     *  which is the address that reached this machine. */
    private fun doorOnly(call: ApplicationCall): String {
        val host = call.request.headers[HttpHeaders.Host]?.takeIf(String::isNotBlank) ?: "127.0.0.1:${share.port}"
        return "$machine no longer shares one command at an address of its own; its door serves every model it has. " +
            "on another machine, run: splice remote add http://$host --as claude-remote"
    }

    /** [rest], the path after `/door`: what another machine reads there (GET), or a turn or a count it posts (POST).
     *  Any other method is answered as a path the door does not have, as a team's door answers it (TeamDoorRoute). */
    private suspend fun atDoor(call: ApplicationCall, rest: List<String>) {
        val door = door ?: return ShareErrors.refuse(call, HttpStatus.NOT_FOUND, "$machine runs no door")
        when (call.request.httpMethod) {
            HttpMethod.Get -> doorRead(call, door, rest)
            HttpMethod.Post -> doorPost(call, door, rest)
            else -> notAtDoor(call)
        }
    }

    /** What another machine reads at the door: the launch its `claude` starts with, or the door's models. */
    private suspend fun doorRead(call: ApplicationCall, door: ShareDoor, rest: List<String>) {
        when (rest) {
            listOf(HEAD_LAUNCH_ROUTE) -> doorLaunch(call, door)
            doorModels -> door.models(call)
            else -> notAtDoor(call)
        }
    }

    /** A turn or a count another machine posts to the door. */
    private suspend fun doorPost(call: ApplicationCall, door: ShareDoor, rest: List<String>) {
        when (rest) {
            doorMessages, doorCount -> doorTurn(call, door, counting = rest == doorCount)
            else -> notAtDoor(call)
        }
    }

    private suspend fun notAtDoor(call: ApplicationCall) =
        ShareErrors.refuse(call, HttpStatus.NOT_FOUND, "no such path on $machine's door")

    /** A turn, or a count when [counting], posted to the door: its body must be JSON, as every turn's here must. */
    private suspend fun doorTurn(call: ApplicationCall, door: ShareDoor, counting: Boolean) {
        if (!sentAsJson(call)) {
            return ShareErrors.refuse(call, HttpStatus.BAD_REQUEST, "a turn's body must be application/json")
        }
        door.answer(call, counting)
    }

    /** `GET /door/launch`: what another machine's `claude` launches with; 503 while the heads are still starting. */
    private suspend fun doorLaunch(call: ApplicationCall, door: ShareDoor) {
        val launch = door.launch()
        if (launch == null) {
            val why = "$machine's door $DOOR_STARTING"
            return ShareErrors.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, why)
        }
        call.respondText(json.encodeToString(SharedDoorLaunch.serializer(), launch), ContentType.Application.Json)
    }

    /** Why this request may not be answered at all, or null when it may: LanAdmission's two checks, and no Origin,
     *  which a browser puts on every request a page posts and Claude Code puts on none. */
    private fun admissionRefusal(call: ApplicationCall): String? {
        val host = call.request.headers[HttpHeaders.Host]
        return admission.refusal(call.request.origin.remoteAddress)
            ?: "this Host is not one of this machine's names".takeUnless { admission.admitsHost(host) }
            ?: "a web page may not reach this machine's door".takeIf { HttpHeaders.Origin in call.request.headers }
    }

    /** Whether [call] says its body is application/json, in any case and with any parameters. Read from the header as
     *  sent: Ktor's parser throws on a value that names no media type, such as "json", and its exception (a plain
     *  Exception) answered that turn with a 500 in plain text instead of this refusal (PR #247 review r2). */
    private fun sentAsJson(call: ApplicationCall): Boolean =
        call.request.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            .equals(ContentType.Application.Json.toString(), ignoreCase = true)
}

// All interfaces: LanAdmission decides who is answered, by source address and Host, before anything else runs. On a
// host with IPv6 the JDK binds this wildcard as `::`, so IPv6 sources on the LAN reach it too.
private const val SHARE_BIND_HOST = "0.0.0.0"

// The paths after `/door` that a turn and a count are posted to, as Claude Code's Mantle dialect posts them.
private const val DOOR_MESSAGES_SEGMENT = "messages"
private const val DOOR_COUNT_SEGMENT = "count_tokens"

// The first path segment of peer messaging on this listener, and the one after it a message is posted to.
private const val PEERS_SEGMENT = "peers"
private const val PEERS_SEND_SEGMENT = "send"

// why: a peer's text is at most 32 KiB (docs/specs/peer-messaging.md 1.1); JSON can escape each of its bytes to six,
// so 256 KiB holds every message that can be sent and bounds what a caller can make this machine read.
private const val PEER_BODY_MAX_BYTES = 262_144

// The path after `/door` another machine's discovery reads the door's models from.
private const val DOOR_MODELS_SEGMENT = "models"

// why: a stop lets requests already in the listener finish for a second before it closes; a relayed turn still
// streaming is cut, and the other machine's Claude Code retries it as it retries any cut turn.
private const val SHARE_STOP_GRACE_MS = 1_000L

// why: the most a daemon stop waits on this listener in all, so a relay stuck on a head cannot hold up a restart.
private const val SHARE_STOP_TIMEOUT_MS = 5_000L
