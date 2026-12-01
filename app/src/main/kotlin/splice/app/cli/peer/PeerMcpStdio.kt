package splice.app.cli.peer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.app.cli.AdminSupport
import splice.app.control.peer.PEER_MCP_ENDPOINT
import splice.app.control.peer.PeerMcpWire
import splice.client.mcp.MCP_CONFIG_FLAG
import splice.client.mcp.PEER_MCP_SERVER
import splice.control.mcp.inprocess.InProcessMcpHost
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.config.InstallPaths
import splice.core.config.KeyStorePath
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.owner.PeerOwnerProcesses
import splice.sessions.peer.store.PeerStore

/** Owner ancestry and liveness source for [PeerMcpStdio]. */
internal interface PeerStdioProcesses {
    fun ancestors(): List<NativeProcess>

    fun live(owner: NativeProcess): Boolean
}

/** Control-plane POST transport for [PeerMcpStdio]. */
internal fun interface PeerMcpPost {
    operator fun invoke(endpoint: String, bearer: String, body: String, timeoutMs: Int): PostReading
}

internal class LivePeerStdioProcesses(private val processes: PeerOwnerProcesses = PeerOwnerProcesses()) :
    PeerStdioProcesses {
    override fun ancestors(): List<NativeProcess> = processes.ancestors()

    override fun live(owner: NativeProcess): Boolean = processes.live(owner)
}

/** A stdio session picks its peer from kernel ancestry, never from tool arguments or an inherited key. */
internal class PeerMcpStdio(
    private val env: EnvReader,
    private val processes: PeerStdioProcesses = LivePeerStdioProcesses(),
    private val post: PeerMcpPost = PeerMcpPost(ControlPlaneClient::post),
) {
    private val protocol = InProcessMcpHost { _, _, _ -> UnboundPeerTools }
    private val endpoint = "http://127.0.0.1:${AdminSupport.controlPort(env)}$PEER_MCP_ENDPOINT"
    private val settings = KeyStorePath.defaultPath(env).toAbsolutePath().parent
    private var binding: OwnedPeer? = null

    suspend fun run(args: List<String>): Int? {
        if (args.isNotEmpty()) return null
        System.`in`.bufferedReader(Charsets.UTF_8).use { input ->
            while (true) answer(input.readLine() ?: break)?.let(::println)
        }
        return PeerExit.DONE
    }

    suspend fun answer(line: String): String? {
        val request = JsonScalars.objectOrNull(Json, line)
        if (JsonScalars.str(request, "method") != "tools/call") {
            return protocol.post(PEER_MCP_SERVER, null, line, null, null)?.body
        }
        return forward(line, request?.get("id"))
    }

    private fun forward(line: String, id: JsonElement?): String? {
        val hadCached = binding != null
        val firstKey = liveKey(binding ?: resolve()?.also { binding = it })
        if (firstKey == null) {
            binding = null
            return if (hadCached) {
                retryResolved(line, id, rejectedKey = null, fallback = null)
            } else {
                unavailable(id, null)
            }
        }
        val firstResult = post(endpoint, firstKey, line, CALL_TIMEOUT_MS)
        val okBody = okBody(firstResult)
        if (okBody != null) return okBody
        val retry = firstResult is PostReading.Answered
        if (retry) binding = null
        return if (retry && hadCached) {
            retryResolved(line, id, rejectedKey = firstKey, fallback = firstResult)
        } else {
            unavailable(id, firstResult)
        }
    }

    private fun retryResolved(
        line: String,
        id: JsonElement?,
        rejectedKey: String?,
        fallback: PostReading?,
    ): String? {
        val freshKey = liveKey(resolve()?.also { binding = it })
        if (freshKey == null || freshKey == rejectedKey) {
            binding = null
            return unavailable(id, fallback)
        }
        val retryResult = post(endpoint, freshKey, line, CALL_TIMEOUT_MS)
        val okBody = okBody(retryResult)
        if (okBody != null) return okBody
        if (retryResult is PostReading.Answered) binding = null
        return unavailable(id, retryResult)
    }

    private fun liveKey(owned: OwnedPeer?): String? =
        owned?.takeIf { processes.live(it.owner) }?.key()

    private fun okBody(result: PostReading): String? =
        (result as? PostReading.Answered)?.reply?.takeIf { it.status in ControlPlaneClient.OK_RANGE }?.body

    private fun unavailable(id: JsonElement?, result: PostReading?): String? {
        val reason = when (result) {
            PostReading.CutAfterSending -> "the control plane stopped answering; the message may have gone out"
            PostReading.NotConnected -> "the control plane is not reachable"
            is PostReading.Answered, null -> "no live auto-subscribed harness owns this MCP session"
        }
        return id?.let {
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", UnboundPeerTools.unavailable(reason))
            }.toString()
        }
    }

    private fun resolve(): OwnedPeer? {
        // Reopen the store so discovery can see registrations made after stdio was launched.
        val current = PeerStore(settings)
        val owners = current.nativeOwners
        val candidates = current.list().filter { it.name in current.harnesses || it.name in current.codexThreads }
        val namedThread = env(CODEX_THREAD_ENV)
        val match = processes.ancestors().firstNotNullOfOrNull { owner ->
            val matching = candidates.filter { owners[it.name] == owner }
            matching.singleOrNull() ?: matching.singleOrNull { current.codexThreads[it.name]?.thread == namedThread }
                ?.takeIf { namedThread != null }
        } ?: return null
        val owner = owners[match.name] ?: return null
        return OwnedPeer(match.name, match.sessionId, owner, current)
    }

    private data class OwnedPeer(
        val name: String,
        val sessionId: String,
        val owner: NativeProcess,
        val store: PeerStore,
    ) {
        fun key(): String? = store.ownedKeys.read(name, sessionId, owner)
    }
}

/** Discovery needs no peer credential and can finish before a harness's SessionStart hook runs. */
private object UnboundPeerTools : InProcessMcpServer {
    override fun tools(): JsonArray = PeerMcpWire.tools

    override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject =
        unavailable("no live auto-subscribed harness owns this MCP session")

    override fun resources(): JsonArray = JsonArray(emptyList())

    override fun read(uri: String): JsonArray? = null

    fun unavailable(reason: String): JsonObject = buildJsonObject {
        put("isError", true)
        putJsonArray("content") {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", buildJsonObject { put("status", "unavailable"); put("reason", reason) }.toString())
                },
            )
        }
    }
}

/** The launch carries a command and args only. The command proves its own parent at run time. */
internal class PeerMcpLaunch(env: EnvReader) {
    val command: String = InstallPaths(envReader = env).binDir.resolve("splice").toAbsolutePath().toString()
    val args: List<String> = listOf("peer", "mcp")

    /** Claude Desktop's command line [argv] with the peer server after its words, before a `--`: the line may start with
     *  another wrapper in front of Claude Code, which hands Claude Code the words after its own. */
    fun claudeArgs(argv: List<String>): List<String> {
        val split = argv.indexOf("--").takeIf { it >= 0 } ?: argv.size
        return argv.take(split) + listOf(MCP_CONFIG_FLAG, config().toString()) + argv.drop(split)
    }

    /** A splice launch's recipe [argv], Claude Code's binary first, with the peer server right after the binary as the
     *  one word `--mcp-config=<json>`, which takes no word after it as a value: every other word keeps the meaning it
     *  had, an option left without its value included. A relaunch knows the word as splice's (LaunchRecipeArgs). */
    fun inFront(argv: List<String>): List<String> = argv.take(1) + "$MCP_CONFIG_FLAG=${config()}" + argv.drop(1)

    private fun config(): JsonObject = buildJsonObject { putJsonObject("mcpServers") { put(PEER_MCP_SERVER, entry()) } }

    fun entry(): JsonObject = buildJsonObject {
        put("type", "stdio")
        put("command", command)
        put("args", JsonArray(args.map(::JsonPrimitive)))
    }
}
