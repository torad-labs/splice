// NEW: Dec 29, 2026: the peer routes as the daemon mounts them (PeersMount), for a test that posts to them over HTTP: a
// real peer store and mailbox, each key read from its peer.key. What leaves the daemon is a stand-in the test names:
// the inboxes messages go to, `seatd`, the helpers, the Desktop chats and the owner's other machines.
package splice.sessions.peercontrol

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.StdioMgmtKey
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import splice.share.client.PeerDestination
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal const val RIG_INBOX_ACK = "/api/peers/self/inbox/ack"
internal const val RIG_SEND = "/api/peers/self/send"

/** The inboxes messages go to: what each session was shown, and what each write to one comes to, in turn. */
internal class RigInboxes(vararg outcomes: SendOutcome) : PeerOutbox {
    val shown = ConcurrentLinkedQueue<String>()
    private val next = ConcurrentLinkedQueue(outcomes.toList())

    override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?): SendOutcome {
        shown += "${target.name}: $text"
        return next.poll() ?: SendOutcome.Submitted(msgId ?: "m-${shown.size}")
    }

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean = true
}

/** The helpers that run: a peer in [sockets] has one. */
internal class RigHelpers : PeerHelpers {
    val sockets = ConcurrentHashMap<String, String>()

    override suspend fun start(name: String): Long? = running(name)?.pid

    override suspend fun stop(name: String) {
        sockets.remove(name)
    }

    override fun reload(name: String) = Unit

    override fun running(name: String): RunningHelper? = sockets[name]?.let { RunningHelper(1L, it) }
}

/** What a test does while a route waits on something outside the daemon. */
internal fun interface Meanwhile {
    suspend fun happens()
}

/** Another machine, [there] when one answers: it lists [listed], and [looking] happens while it is asked. */
internal class RigMachine(
    private val listed: List<RemotePeer> = emptyList(),
    private val looking: Meanwhile = Meanwhile { },
    private val there: PeerSelfRig? = null,
) : TailnetPeerSends {
    val posted = ConcurrentLinkedQueue<JsonObject>()

    override suspend fun destination(to: String): PeerDestination =
        if ('@' in to) {
            PeerDestination.Machine(to.substringBefore('@'), to.substringAfter('@'))
        } else {
            PeerDestination.Here(to)
        }

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted += body
        val answer = there?.fromElsewhere?.send("laptop", body) ?: return TailnetPeerReply.Answered(202, body)
        return TailnetPeerReply.Answered(answer.status, answer.body)
    }

    override suspend fun directory(): List<RemotePeer> = listed.also { looking.happens() }

    override suspend fun remote(query: String): List<RemotePeer> = directory().filter { it.answers(query) }

    override fun heard(peer: RemotePeer) = Unit
}

/** The stand-ins one rig takes, and the sessions the registry holds. */
internal data class RigOutside(
    val records: List<SessionRecord> = emptyList(),
    val inboxes: PeerOutbox = RigInboxes(),
    val seatd: SeatdCommandRunner? = null,
    val machine: TailnetPeerSends = RigMachine(),
    val desktop: DesktopProjectDelivery? = null,
    val log: LogSink = LogSink { },
)

internal class PeerSelfRig(dir: Path, outside: RigOutside = RigOutside()) {
    private val dir: Path = Files.createDirectories(dir)
    val store = PeerStore(dir.resolve("settings"))
    val helpers = RigHelpers()
    val mail = PeerMailbox(store, dir.resolve("state"), outside.log)

    /** This test's own process, which owns the peers that need a live owner. */
    val self: NativeProcess = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
    private val parts = PeerParts(
        store,
        object : SessionSource {
            override fun read(): List<SessionRecord> = outside.records

            override fun list(): SessionListing = SessionListing(outside.records)
        },
        outside.inboxes,
        PeerServiceSource { PeerServices(helpers, mail) },
        outside.log,
        seatd = outside.seatd?.let { SeatdPeerBridge(it) },
        desktopDelivery = outside.desktop,
    )
    private val rate = PeerSendRate()
    private val limits = PeerLimits(store)
    private val sending = PeerSendRoute(parts, rate, limits, outside.machine)
    private val own = PeerSelfRoutes(parts)
    private val tools = PeerMcpTools(parts, sending, own, policies = null)

    /** What the share listener hands a message from another machine to. */
    val fromElsewhere = TailnetPeerInbox(
        parts,
        sending.drivers,
        PeerManagementRoutes(parts, rate, limits, sending.rows),
        outside.machine,
        sending.rows,
        TailnetStandIns(parts, outside.machine, sending.rows),
    )

    /** The routes these tests post to, at their own paths, with the peer's key read as the peer door reads it. */
    fun mount(route: Route) {
        route.post("/api/peers") { PeerRegisterRoute(parts).register(call) }
        route.put("/api/peers/{name}/webhook") { PeerWebhookRoutes(parts).set(call) }
        route.post(RIG_SEND) { principal(call)?.let { sending.send(call, it) } }
        route.post(RIG_INBOX_ACK) { principal(call)?.let { own.ack(call, it) } }
        route.post(PEER_MCP_ENDPOINT) { principal(call)?.let { tools.post(call, it) } }
        val relay = PeerMcpRelay(dir.resolve("settings"), StdioMgmtKey { null })
        route.post(PEER_MCP_RELAY_ENDPOINT) { relay.answer(call) }
    }

    private suspend fun principal(call: ApplicationCall): PeerPrincipal? {
        val peer = store.principal(call.request.headers[HttpHeaders.Authorization])
        if (peer == null) call.respond(HttpStatusCode.Unauthorized)
        return peer
    }

    /** Registers [name], or brings it up to date, and answers its session id. */
    suspend fun peer(
        name: String,
        sendTo: List<String> = listOf("*"),
        seat: String? = null,
        owner: NativeProcess? = null,
        harness: String? = null,
    ): String {
        val label = PeerLabel(seat, seat)
        val native = harness != null
        val asked = PeerRequest(name, dir.toString(), sendTo, owner, native, harness, label)
        return when (val answer = store.register(asked, emptySet())) {
            is PeerRegistration.Registered -> answer.config.sessionId
            is PeerRegistration.Refused -> error("$name was not registered: ${answer.reason}")
        }
    }

    /** The peer the MCP tools are called as: this process owns it, as a Claude Code session owns its own. */
    suspend fun caller(sendTo: List<String> = listOf("*")): String =
        peer("caller", sendTo, owner = self, harness = "claude-code")

    fun key(name: String): String = Files.readString(store.keyFile(name)).trim()

    suspend fun post(client: HttpClient, path: String, key: String, body: String): RigReply =
        reply(
            client.post(path) {
                header(HttpHeaders.Authorization, "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(body)
            },
        )

    suspend fun setWebhook(client: HttpClient, name: String, body: String): RigReply =
        reply(
            client.put("/api/peers/$name/webhook") {
                contentType(ContentType.Application.Json)
                setBody(body)
            },
        )

    /** One tool call as the caller of [key], and the JSON the tool answered with. */
    suspend fun tool(client: HttpClient, key: String, name: String, arguments: String): JsonObject {
        val params = """{"name":"$name","arguments":$arguments}"""
        val call = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":$params}"""
        val result = post(client, PEER_MCP_ENDPOINT, key, call).body.getValue("result").jsonObject
        val text = JsonScalars.str(result.getValue("content").jsonArray.single().jsonObject, "text")
        return Json.parseToJsonElement(text.orEmpty()).jsonObject
    }

    private suspend fun reply(response: HttpResponse): RigReply =
        RigReply(response.status, Json.parseToJsonElement(response.bodyAsText()).jsonObject)
}

internal data class RigReply(val status: HttpStatusCode, val body: JsonObject) {
    val error: String? get() = JsonScalars.str(body, "error")
}

/** Sessions of the registry, each on a socket of its own. */
internal object RigSessions {
    fun live(name: String, pid: Long = 42L, procStart: String? = "900", kind: String = "interactive") = SessionRecord(
        sessionId = "id-of-$name",
        name = name,
        status = SessionStatus("idle"),
        route = SessionRoute.Unknown,
        availability = SessionAvailability.LIVE,
        process = SessionProcess(pid, "/w", 1L, 1L, "/run/x/$pid.sock", procStart = procStart),
        client = SessionClient(kind, "2.1.0", 1),
    )
}

/** `seatd` with a seat for each of [seats], and [during] happening while a command it names runs. */
internal class RigSeatd(private val seats: List<String>, private val during: Map<String, Meanwhile> = emptyMap()) :
    SeatdCommandRunner {
    /** The commands that did something to a seat or read one, in order. */
    val ran = ConcurrentLinkedQueue<String>()

    override suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult {
        val command = args.first()
        during[command]?.happens()
        if (command == "list") {
            val rows = seats.mapIndexed { i, seat -> """{"seat":"$seat","pid":${FIRST_SEAT_PID + i},"exited":false}""" }
            return ok("""{"seats":[${rows.joinToString(",")}]}""")
        }
        ran += args.filter { it != "--json" }.joinToString(" ")
        val lines = args.getOrNull(args.indexOf("--lines") + 1)?.takeIf { "--lines" in args }?.toLong()
        return if (lines != null && lines < 1) {
            SeatdExecResult(2, "", "--lines takes a positive number")
        } else {
            ok("""{"seat":"${args[1]}","text":"scrollback"}""")
        }
    }

    private fun ok(result: String) = SeatdExecResult(0, """{"ok":true,"result":$result}""", "")
}

// Above any pid a kernel gives, so a seat here is never a process of this machine.
private const val FIRST_SEAT_PID = 9_000_001
