// NEW: what the harness tests stand on (docs/specs/harness.md): a provider that records every request it is sent and
// answers on each dialect's own path (Anthropic's Messages, Chat Completions, Responses), a worker outside splice that
// answers in JSON lines the way it is told to, and real heads with the capabilities a test declares, on the provider a
// test hands in, which the test sends requests to the way Claude Code sends them.
package splice.harness

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.budget.HeadBudget
import splice.core.budget.NoHeadBudget
import splice.core.capability.Capability
import splice.core.capability.CapabilityFailure
import splice.core.capability.CapabilityField
import splice.core.capability.CapabilityLimits
import splice.core.capability.CapabilityNotice
import splice.core.capability.CapabilityResult
import splice.core.capability.CapabilityWork
import splice.core.capability.CapabilityWorker
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.server.ServedTurnBoard
import splice.core.server.ServedTurns
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.WatchdogBudget
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.MonoClock
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.harness.agent.AgentToolPort
import splice.harness.agent.NoAgentTools
import splice.harness.capabilities.HarnessInputs
import splice.harness.capabilities.HeadHarness
import splice.harness.capabilities.WorkerKeys
import splice.harness.capabilities.WorkerMcpServers
import splice.harness.hook.ModeHookPort
import splice.harness.hook.NoModeHooks
import splice.harness.workers.GathererHeads
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.compact.SessionProjectLookup
import splice.head.headDeps
import splice.head.port.TurnHarness
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.seconds

/** The head every rig serves, as splice.toml names it. */
public const val HEAD: String = "astra"

/** Claude Code 2.1.326's user agent in a terminal, and in a print-mode run. */
public const val INTERACTIVE_AGENT: String = "claude-cli/2.1.326 (external, cli)"
public const val PRINT_AGENT: String = "claude-cli/2.1.326 (external, sdk-cli)"

/** One request, sent the way Claude Code sends one: a turn streams and carries tools. */
public data class Turn(
    val session: String,
    val messages: String,
    val userAgent: String = INTERACTIVE_AGENT,
    val agent: String? = null,
    val tools: Boolean = true,
    /** The client's own tools, where it sends any. */
    val toolNames: List<String> = listOf("Read"),
    val model: String = "claude-astra--astra-large",
    val system: String? = null,
    val stream: Boolean = true,
)

/** How the worker answers: with [status] and, from a 200, [lines]; [held] answers only once the rig lets go. */
public data class WorkerReply(val lines: List<String>, val status: Int = 200, val held: Boolean = false)

/** What a worker was posted: the capability it was asked for, the session, and the fields it was sent. */
public data class Asked(val capability: String, val session: String, val fields: JsonObject = JsonObject(emptyMap()))

/** What a rig head's turn reaches besides its capabilities: the MCP servers its sessions load, the modes' hooks,
 *  mode-offered agent tools/prompts, and the heads a gatherer can be started on. */
public data class RigWorkers(
    public val mcpServers: WorkerMcpServers = WorkerMcpServers { _, _ -> emptyMap() },
    public val hooks: ModeHookPort = NoModeHooks,
    public val tools: AgentToolPort = NoAgentTools,
    public val policyResolver: ToolSurfacePolicyResolver? = null,
    public val gatherers: GathererHeads = GathererHeads { null },
    /** The process the head's daemon is, where a test has a second one. */
    public val daemon: ProcessHandle = ProcessHandle.current(),
    /** Where the head says how a turn a listener relayed went, and asks between its rounds; a test plays the
     *  listener on it. */
    public val served: ServedTurns = ServedTurnBoard(),
    /** The daily budget of the provider that serves the head; none unless a test sets one. */
    public val budget: HeadBudget = NoHeadBudget,
)

public class CapabilityRig(private val tmp: Path) : AutoCloseable {
    /** Each request the provider was sent, its body as it arrived. */
    public val provider: MutableList<String> = CopyOnWriteArrayList()

    /** Each post the worker got, in the order it got them. */
    public val asked: MutableList<Asked> = CopyOnWriteArrayList()

    /** Each log line the harness wrote. */
    public val logs: MutableList<String> = CopyOnWriteArrayList()

    /** How the worker answers a post, by the capability it is for. */
    @Volatile public var reply: (String) -> WorkerReply = { name -> result("$name found src/main.ts:10-42.") }

    /** What a held answer waits for: the rig closing. */
    private val letGo = CompletableFuture<Unit>()

    /** The Messages stream the provider answers a request body with, where a test scripts one; null answers as always. */
    @Volatile public var messages: (String) -> String? = { null }

    /** What went wrong in a scripted answer, which the client only sees as a closed connection. */
    private val broken: MutableList<Throwable> = CopyOnWriteArrayList()

    private val upstream = server("/") { ex ->
        val body = ex.requestBody.readAllBytes().decodeToString()
        provider += body
        val path = ex.requestURI.path
        val stream = messages(body) ?: when {
            path.endsWith("/chat/completions") -> CHAT_STREAM
            path.endsWith("/responses") -> RESPONSES_STREAM
            else -> MESSAGES_STREAM
        }
        answer(ex, HTTP_OK, stream, "text/event-stream")
    }

    private val worker = server("/work") { ex ->
        val body = Json.parseToJsonElement(ex.requestBody.readAllBytes().decodeToString()).jsonObject
        val capability = body.getValue("capability").jsonPrimitive.content
        asked += Asked(capability, body.getValue("session").jsonPrimitive.content, body.getValue("fields").jsonObject)
        val now = reply(capability)
        if (now.held) letGo.get(HELD_S, TimeUnit.SECONDS)
        answer(ex, now.status, now.lines.joinToString("") { "$it\n" }, "application/x-ndjson")
    }

    /** Each head the rig started, and the folder it writes in. */
    private val heads = LinkedHashMap<HeadServer, Path>()
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }

    public val workerUrl: String get() = "http://127.0.0.1:${worker.address.port}/work"

    /** A port held without listening on it, so no other test can take it. */
    private val unanswered = Socket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    /** A URL nothing listens on. */
    public val nobody: String get() = "http://127.0.0.1:${unanswered.localPort}/work"

    /** A capability on this rig's head with splice.toml's defaults: a main thread's interactive first turn, its
     *  text placed in the first user message, sixty seconds, failing open. */
    public fun capability(name: String, url: String = workerUrl): Capability = Capability(
        name = name,
        heads = listOf(HEAD),
        result = CapabilityResult(),
        notice = CapabilityNotice("Reading the task", "cyan"),
        limits = CapabilityLimits(timeoutS = 60, onFailure = CapabilityFailure.OPEN),
        work = CapabilityWork(CapabilityWorker.Http(url, null), listOf(CapabilityField.FIRST_USER_MESSAGE)),
    )

    /** A started head declaring [capabilities] in this order, its threads recorded under [records], whose sessions all
     *  work in [folder] (none when null) and reach [workers], serving the provider [dialect] builds from the head's
     *  tuning: Anthropic's Messages passed through, unless a test names another. */
    public fun head(
        capabilities: List<Capability>,
        records: Path = tmp.resolve("records"),
        folder: Path? = null,
        workers: RigWorkers = RigWorkers(),
        dialect: (ProviderTuning) -> Provider = { PassthroughProvider(it, PassthroughQuirks(providerTag = HEAD)) },
    ): HeadServer = runBlocking {
        val dir = Files.createDirectories(tmp.resolve("head-${heads.size}"))
        val harness = HarnessInputs(
            capabilities,
            records,
            WorkerKeys { null },
            gatherers = workers.gatherers,
            mcpServers = workers.mcpServers,
            tools = workers.tools,
            hooks = workers.hooks,
        ).takeIf { capabilities.isNotEmpty() || workers.hooks !== NoModeHooks || workers.tools !== NoAgentTools }
            ?.let {
                HeadHarness(daemon = workers.daemon)
                    .of(HEAD, it, LogSink { logs += it }, ElapsedClock(MonoClock::nowMs))
            }
        val deps = headDeps(
            tmp = dir,
            log = LogSink { logs += it },
            seams = HeadDeps.HeadSeams(
                session = sessions(folder, harness, workers),
                reports = HeadDeps.HeadReports(served = workers.served),
            ),
        )
        val server = HeadServer(
            provider = dialect(tuning()),
            listenPort = 0,
            deps = deps.copy(quotaBundle = deps.quotaBundle.copy(budget = workers.budget)),
        )
        server.start()
        heads[server] = dir
        server
    }

    private fun sessions(folder: Path?, harness: TurnHarness?, workers: RigWorkers) =
        HeadDeps.SessionSeams(
            sessionProject = SessionProjectLookup { folder },
            harness = harness,
            policyResolver = workers.policyResolver,
        )

    /** The perf rows [head] wrote, oldest first. */
    public fun perfRows(head: HeadServer): List<JsonObject> {
        val file = heads.getValue(head).resolve("perf.jsonl")
        if (!Files.exists(file)) return emptyList()
        return Files.readAllLines(file).filter(String::isNotBlank).map { Json.parseToJsonElement(it).jsonObject }
    }

    /** Sends [turn] to [head], with [headers] of the caller's own beside Claude Code's, and answers what the client's
     *  stream carried. */
    public suspend fun send(head: HeadServer, turn: Turn, headers: Map<String, String> = emptyMap()): String =
        response(head, turn, headers).bodyAsText()

    public suspend fun response(
        head: HeadServer,
        turn: Turn,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse =
        client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            header("User-Agent", turn.userAgent)
            header("x-claude-code-session-id", turn.session)
            turn.agent?.let { header("x-claude-code-agent-id", it) }
            headers.forEach { (name, value) -> header(name, value) }
            setBody(body(turn))
        }

    /** What [head] answers a `count_tokens` of [turn], asked the way Claude Code asks before it sends one. */
    public suspend fun counted(head: HeadServer, turn: Turn): Long {
        val answer = client.post("http://127.0.0.1:${head.port}/v1/messages/count_tokens") {
            header("Content-Type", "application/json")
            header("User-Agent", turn.userAgent)
            header("x-claude-code-session-id", turn.session)
            setBody(body(turn))
        }.bodyAsText()
        return Json.parseToJsonElement(answer).jsonObject.getValue("input_tokens").jsonPrimitive.content.toLong()
    }

    /** Polls [done] with a deadline, never a sleep for a duration (kt-tests-no-wall-clock). */
    public fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_S)
        while (!done()) {
            check(System.nanoTime() < deadline) { "never happened within $AWAIT_S s: $what" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(POLL_MS))
        }
    }

    override fun close() {
        letGo.complete(Unit)
        runBlocking { heads.keys.forEach { it.stop() } }
        upstream.stop(0)
        worker.stop(0)
        client.close()
        unanswered.close()
        broken.firstOrNull()?.let { throw AssertionError("the rig could not answer a request", it) }
    }

    private fun body(turn: Turn): String {
        val own = turn.toolNames.joinToString(",") { """{"name":"$it","input_schema":{"type":"object"}}""" }
        val tools = if (turn.tools) """"tools":[$own],""" else ""
        val system = turn.system?.let { """"system":${Json.encodeToString(it)},""" }.orEmpty()
        return """{"model":"${turn.model}","stream":${turn.stream},"max_tokens":64,$tools$system""" +
            """"messages":${turn.messages}}"""
    }

    private fun tuning() = ProviderTuning(
        name = ProviderName(key = HEAD, label = "claude-astra"),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-astra--",
            models = listOf(
                ModelEntry("astra-large", "Astra Large", contextWindow = WINDOW),
                ModelEntry("astra-small", "Astra Small", contextWindow = WINDOW),
            ),
            defaultContextWindow = WINDOW,
        ),
        pinnedModel = "astra-large",
        auth = KeyAuth(),
        locations = ProviderLocations(baseUrl = "http://127.0.0.1:${upstream.address.port}"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    )

    private fun server(path: String, handle: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext(path) { ex ->
                // an IOException is a client that left before its answer
                ex.use { runCatching { handle(ex) }.onFailure { if (it !is IOException) broken += it } }
            }
            start()
        }

    private fun answer(ex: HttpExchange, status: Int, text: String, type: String) {
        val bytes = text.toByteArray()
        ex.responseHeaders.add("Content-Type", type)
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
    }

    private class KeyAuth : RefreshableAuthProvider {
        override suspend fun credentials(): Credentials = Credentials.ApiKey("provider-key", "x-api-key", "")
        override suspend fun refresh(): Credentials = credentials()
        override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
    }
}

/** A worker's answers: a result carrying [text], a refusal with [reason]. */
public fun result(text: String): WorkerReply =
    WorkerReply(listOf("""{"type":"result","text":${Json.encodeToString(text)}}"""))

public fun refusal(reason: String): WorkerReply = WorkerReply(listOf("""{"type":"refusal","reason":"$reason"}"""))

/** A conversation's opening: what the person typed, as Claude Code sends it, with nothing answered yet. */
public fun opening(text: String): String = """[{"role":"user","content":[{"type":"text","text":"$text"}]}]"""

/** The same conversation one exchange later. */
public fun later(text: String, next: String): String =
    """[{"role":"user","content":[{"type":"text","text":"$text"}]},""" +
        """{"role":"assistant","content":[{"type":"text","text":"ok"}]},""" +
        """{"role":"user","content":[{"type":"text","text":"$next"}]}]"""

/** The conversation's opening user turn in [raw], a request on any wire: the run of user items, in `messages` or in
 *  `input`, from the first one to the first that is not one, as JSON. */
public fun openingUserTurn(raw: String): String {
    val body = Json.parseToJsonElement(raw).jsonObject
    val items = (body["messages"] ?: body["input"])?.jsonArray.orEmpty()
    val user = { item: JsonElement -> item.jsonObject["role"]?.jsonPrimitive?.content == "user" }
    return JsonArray(items.dropWhile { !user(it) }.takeWhile(user)).toString()
}

/** The texts of the first user message of [raw], a request on Anthropic's Messages wire. */
public fun firstUserTexts(raw: String): List<String> {
    val messages = Json.parseToJsonElement(raw).jsonObject.getValue("messages").jsonArray
    val first = messages.first { it.jsonObject["role"]?.jsonPrimitive?.content == "user" }.jsonObject
    return first.getValue("content").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
}

private const val HTTP_OK = 200
private const val WINDOW = 200_000L
private const val HELD_S = 60L
private const val AWAIT_S = 20L
private const val POLL_MS = 5L

/** What each wire's provider answers every request with: a short text, then the end of the message. */
private const val MESSAGES_STREAM =
    "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}\n\n" +
        "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0," +
        "\"content_block\":{\"type\":\"text\"}}\n\n" +
        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0," +
        "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok from the provider\"}}\n\n" +
        "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
        "event: message_delta\ndata: {\"type\":\"message_delta\"," +
        "\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n" +
        "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

private const val CHAT_STREAM =
    "data: {\"choices\":[{\"delta\":{\"content\":\"ok from the provider\"},\"finish_reason\":\"stop\"}]," +
        "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n\ndata: [DONE]\n\n"

private const val RESPONSES_STREAM =
    "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"message\"}}\n\n" +
        "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"ok from the provider\"}\n\n" +
        "data: {\"type\":\"response.output_item.done\",\"output_index\":0}\n\n" +
        "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_rig\",\"status\":\"completed\"," +
        "\"output\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}}\n\n"
