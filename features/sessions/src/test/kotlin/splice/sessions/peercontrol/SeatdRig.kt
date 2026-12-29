// The peer routes over a seatd the test writes: a real program on the PATH they are given, which answers each command
// with a script of the test's, so what the bridge makes of an answer, an exit code or a stream is what it makes of
// seatd's. Nothing here reaches a seatd the machine runs. The registered peers are real files under a temporary folder.
package splice.sessions.peercontrol

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path

/** The registered peer that stands for the seat [WORKER_SEAT]. */
internal const val WORKER = "cc-worker"
internal const val WORKER_SEAT = "worker-seat"
private const val CALLER = "cc-caller"

internal class SeatdRig(private val tmp: Path) {
    private val bin = Files.createDirectories(tmp.resolve("seatd bin"))
    private val vars = mapOf(
        "HOME" to Files.createDirectories(tmp.resolve("home")).toString(),
        "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
        "PATH" to bin.toString(),
    )
    val env = EnvReader { vars[it] }
    val runner = ProcessSeatdCommandRunner(env)
    val store = PeerStore(tmp.resolve("settings"))

    /** The daemon's subscription to seatd's events, for a test that holds one. */
    var events: SeatdSeatEvents? = null

    private val parts by lazy {
        val registry = SessionRegistry(
            Files.createDirectories(tmp.resolve("registry")),
            RouteOfPid { SessionRoute.Unknown },
        )
        val bridge = SeatdPeerBridge(runner) { events }
        PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink { }, seatd = bridge)
    }
    private val rate = PeerSendRate()
    private val limits = PeerLimits(store)
    private val sends by lazy { PeerSendRoute(parts, rate, limits, ShareTailnetSends(parts)) }
    private val tools by lazy { PeerMcpTools(parts, sends, PeerSelfRoutes(parts), null) }
    val manage by lazy { PeerManagementRoutes(parts, rate, limits, sends.rows) }

    init {
        program("seatd", "PATH=/usr/bin:/bin\ncd \"\$(dirname \"\$0\")\" || exit 1\n. \"./\$1.sh\"\n")
        program("seatd-pipe", "exit 0\n")
        lists("""{"seats":[{"seat":"$WORKER_SEAT","pid":9001,"exited":false}]}""")
    }

    private fun program(name: String, script: String) {
        val file = Files.writeString(bin.resolve(name), "#!/bin/sh\n$script")
        check(file.toFile().setExecutable(true))
    }

    /** The shell script `seatd [command]` runs, in the folder [file] names files of. */
    fun answers(command: String, script: String) {
        Files.writeString(bin.resolve("$command.sh"), "$script\n")
    }

    fun file(name: String): Path = bin.resolve(name)

    /** `seatd list` answers with [result]. */
    fun lists(result: String) = answers("list", """echo '{"ok":true,"command":"list","result":$result}'""")

    /** Registers [WORKER], which lives as long as seatd says its seat runs. */
    suspend fun worker() {
        val request = PeerRequest(WORKER, tmp.toString(), listOf("*"), label = PeerLabel(WORKER_SEAT, WORKER_SEAT))
        store.register(request, emptySet())
    }

    /** Registers a Claude Code session, owned by this process, whose tools may reach every peer; its bearer. */
    suspend fun caller(): String {
        val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
        store.register(PeerRequest(CALLER, tmp.toString(), listOf("*"), owner, true, "claude-code"), emptySet())
        return "Bearer " + Files.readString(store.keyFile(CALLER)).trim()
    }

    /** The peers' list and a peer's own MCP tools, as the daemon mounts them. */
    fun mount(route: Route) {
        route.get("/api/peers") { manage.list(call) }
        route.post(PEER_MCP_ENDPOINT) {
            tools.post(call, checkNotNull(store.principal(call.request.headers[HttpHeaders.Authorization])))
        }
    }

    /** The names GET /api/peers lists. */
    suspend fun listed(client: HttpClient): List<String> =
        Json.parseToJsonElement(client.get("/api/peers").bodyAsText()).jsonObject.getValue("peers").jsonArray
            .map { JsonScalars.str(it.jsonObject, "name").orEmpty() }

    /** What the MCP tool [name] answers [bearer]'s call with [arguments]. */
    suspend fun tool(client: HttpClient, bearer: String, name: String, arguments: String): JsonObject {
        val reply = client.post(PEER_MCP_ENDPOINT) {
            header(HttpHeaders.Authorization, bearer)
            val params = """{"name":"$name","arguments":$arguments}"""
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":$params}""")
        }.bodyAsText()
        val content = Json.parseToJsonElement(reply).jsonObject.getValue("result").jsonObject.getValue("content")
        return Json.parseToJsonElement(JsonScalars.strOrEmpty(content.jsonArray.single().jsonObject["text"])).jsonObject
    }
}
