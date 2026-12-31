// What the OpenAI route's tests stand on (docs/specs/server-mode.md, F4, openai-route): a scripted server in the
// provider's place that speaks OpenAI's chat API, a head that answers Claude Code's own routes, the door's model
// catalog the route lists, and server mode opened over them the way the daemon opens it (ServerRig). The chat
// dialect's part (what a request goes on as, and how its stream is read) is the daemon's to bring, so here it is stood
// in for by the plainest one that can be told apart on the wire, and what the catalog holds is the daemon's to build
// (its own tests).
package splice.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.server.StreamEdit
import splice.core.topology.ServerConfig
import splice.core.topology.ServerLimits
import splice.core.turn.SERVED_NOTICE_HEADER
import splice.core.turn.ServedNoticeText
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.relay.ChatAsk
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import splice.server.relay.ProviderFilter
import splice.server.relay.RoutedTeamTurn
import splice.server.relay.TeamGateway
import splice.server.routes.ServerAnswer
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** A server that speaks OpenAI's chat API the way a test scripts it, and keeps what it was asked. */
internal class ScriptedBox(private val name: String) {
    /** One request as the server got it: its path and query, its headers by lowercased name, and its body. A header
     *  that came more than once is every value it came with, joined by `, `, so none of them goes unread. */
    data class Asked(val path: String, val headers: Map<String, String>, val body: String)

    val asked = CopyOnWriteArrayList<Asked>()

    @Volatile var response: String = """{"choices":[{"message":{"content":"from $name"}}],$BOX_USAGE}"""

    /** The events a streamed completion answers with. */
    @Volatile var events: List<String> = listOf(WORD_EVENT, USAGE_EVENT, DONE_EVENT)

    /** The pause before each event after the first. */
    @Volatile var gapMs = 0L

    /** How many events go out before the server breaks the stream off; null sends them all and ends it whole. While
     *  it is set, an answer that is no stream breaks off halfway too. */
    @Volatile var cutAfter: Int? = null

    /** What a streamed completion waits for before it answers. */
    @Volatile var gate: CountDownLatch? = null

    /** What every completion waits for before anything of its answer, a refusal included: the server says nothing,
     *  as one does while it prefills a long prompt. */
    @Volatile var prefill: CountDownLatch? = null

    /** What a streamed completion waits for between its response headers and its first event: a server that streams
     *  from a generator answers 200 at once, and prefills after that. */
    @Volatile var afterHeaders: CountDownLatch? = null

    /** What a streamed completion waits for after its first event and before the rest: a server that names the role
     *  at once and then prefills behind it. */
    @Volatile var afterFirst: CountDownLatch? = null

    /** The status a completion is refused with; null answers it. */
    @Volatile var refuses: Int? = null

    /** What a request the server refuses is told; null says the server's own error, in OpenAI's shape. */
    @Volatile var refusal: String? = null

    /** While set, a completion is hung up on with nothing answered. */
    @Volatile var hangsUp = false

    /** Headers of the server's own on every answer it gives, a refusal included: a cookie, a request id. */
    @Volatile var replies: Map<String, String> = emptyMap()

    // The threads that answer. The HTTP server does not own a pool it is given, so stop() ends it.
    private val answering = Executors.newCachedThreadPool()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = answering
        createContext("/v1") { exchange -> exchange.use(::answer) }
        start()
    }

    /** The server's API root, as a provider's `base_url` spells one. */
    val base: String get() = "http://127.0.0.1:${server.address.port}/v1"

    fun stop() {
        gate?.countDown()
        prefill?.countDown()
        afterHeaders?.countDown()
        afterFirst?.countDown()
        server.stop(0)
        answering.shutdown()
    }

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.use { String(it.readBytes()) }
        val headers = exchange.requestHeaders.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString() }
        asked += Asked(exchange.requestURI.toString(), headers, body)
        if (exchange.requestURI.path.endsWith("/models")) models(exchange) else completion(exchange, body)
    }

    private fun models(exchange: HttpExchange) = whole(exchange, BOX_MODELS)

    private fun completion(exchange: HttpExchange, body: String) {
        prefill?.await(GATE_SECONDS, TimeUnit.SECONDS)
        val refused = refuses
        when {
            // Nothing is sent, so closing the exchange hangs up on whoever asked.
            hangsUp -> Unit
            refused != null -> whole(exchange, said(refused), refused)
            "\"stream\":true" in body -> stream(exchange)
            else -> whole(exchange, response)
        }
    }

    /** What a request refused with [status] is told. */
    private fun said(status: Int): String = refusal ?: OWN_ERROR.format(name, status)

    private fun whole(exchange: HttpExchange, json: String, status: Int = 200) {
        val bytes = json.toByteArray()
        replies.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        // An answer that is broken off declared all of itself, so closing it after half cuts the connection.
        exchange.responseBody.write(bytes, 0, if (cutAfter == null) bytes.size else bytes.size / 2)
    }

    private fun stream(exchange: HttpExchange) {
        gate?.await(GATE_SECONDS, TimeUnit.SECONDS)
        val cut = cutAfter
        replies.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        // A stream that is broken off declares more than it sends, so closing it cuts the connection mid-answer.
        exchange.sendResponseHeaders(200, if (cut == null) 0 else CUT_STREAM_LENGTH)
        afterHeaders?.await(GATE_SECONDS, TimeUnit.SECONDS)
        events.take(cut ?: events.size).forEachIndexed { at, event ->
            if (at == 1) afterFirst?.await(GATE_SECONDS, TimeUnit.SECONDS)
            if (at > 0) LockSupport.parkNanos(gapMs * NANOS_PER_MS)
            exchange.responseBody.write("$event\n\n".toByteArray())
            exchange.responseBody.flush()
        }
    }
}

/** The door's model catalog as the OpenAI route reads it (TeamGateway.providerModels): [rows] are the door's rows of
 *  the provider `box`, which the head `team` (`claude-team`) runs, so a grant may call it by any of those names, and a
 *  filter that names none of them gets none of its rows. Null [rows] is a door not open yet. It serves no turn. */
internal class CatalogStandIn(@Volatile var rows: List<JsonObject>? = catalogRows) : TeamGateway {
    /** What one read of the catalog gives; a test moves the pool from inside it. */
    @Volatile var read: () -> List<JsonObject>? = { rows }

    override suspend fun routed(
        call: ApplicationCall,
        voice: RefusalVoice,
        counting: Boolean,
        serves: ProviderFilter,
        mayInspectPending: ProviderFilter,
        person: String,
    ): RoutedTeamTurn? {
        voice.refuse(call, HttpStatus.NOT_FOUND, NO_TEAM_DOOR)
        return null
    }

    override suspend fun models(call: ApplicationCall, voice: RefusalVoice, serves: ProviderFilter) =
        voice.refuse(call, HttpStatus.NOT_FOUND, NO_TEAM_DOOR)

    override suspend fun providerModels(serves: ProviderFilter): List<JsonObject>? =
        read()?.let { listed -> if (serves("box", setOf("box", "team", "claude-team"))) listed else emptyList() }
}

/** A provider that speaks openai-chat, as the daemon describes one to the listener: its `extra_headers` say
 *  `x-box-team: blue`. A request goes on as it was sent, and the stream of one that asked for a stream is read by
 *  [UsageHidden]. */
internal class BoxServer(override val base: String) : ChatServer {
    override suspend fun headers(): Map<String, String> =
        mapOf("Authorization" to "Bearer $BOX_KEY", "x-box-team" to "blue")

    override fun chat(sent: ByteArray): ChatAsk =
        ChatAsk(sent, UsageHidden().takeIf { "\"stream\":true" in String(sent) })
}

/** Stands in for the chat dialect's reading of a stream: the event that carries no choice is left out, and a stream
 *  the server ended without `[DONE]` is given it. */
internal class UsageHidden : StreamEdit {
    private var done = false

    override fun event(event: String): String? {
        if (event == DONE_EVENT) done = true
        return event.takeUnless { "\"choices\":[]" in it }
    }

    override fun ending(): String? = DONE_EVENT.takeUnless { done }
}

/** Server mode over one command, `claude-team`, whose head answers Claude Code's routes and whose provider is what
 *  [upstreams] says. The server's own lines go to [log]. */
internal class OpenAiRig(
    state: Path,
    upstreams: HeadUpstreams,
    limits: ServerLimits = ServerLimits(),
    log: LogSink = LogSink { },
    /** Where a kept-alive completion's silences are waited out. */
    waiter: Waiter = ProcessWaiter(),
    /** Whether the command's head is running; a head that is down is never asked anything. */
    headUp: Boolean = true,
    /** What a test sets in `[server]` beyond the limits: its keepalive, its client table, its aliases. */
    configured: (ServerConfig) -> ServerConfig = { it },
) {
    /** The door's catalog the route lists `claude-team`'s models from; a test sets its rows. */
    val catalog = CatalogStandIn()
    private val rig = ServerRig(log = log, upstreams = upstreams, waiter = waiter, gateway = catalog)
    val port = rig.port
    private val http = HttpClient.newHttpClient()

    private val head = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1") { exchange ->
            exchange.use {
                it.requestBody.use { body -> body.readBytes() }
                // A turn handed on with the minimum client's notice is answered with it, as a head answers one.
                val sent = it.requestHeaders.getFirst(SERVED_NOTICE_HEADER)
                val said = sent?.let(ServedNoticeText()::decode) ?: "from the head"
                val (status, answer) = when (it.requestURI.path) {
                    "/v1/models" -> 200 to HEAD_MODELS
                    "/v1/messages" -> 200 to """{"type":"message","content":[{"type":"text","text":${quoted(said)}}]}"""
                    "/v1/messages/count_tokens" -> 200 to """{"input_tokens":3}"""
                    else -> 404 to HEAD_NO_ROUTE
                }
                it.responseHeaders.add("Content-Type", "application/json")
                it.responseHeaders.add("Request-Id", HEAD_REQUEST_ID)
                it.sendResponseHeaders(status, answer.toByteArray().size.toLong())
                it.responseBody.write(answer.toByteArray())
            }
        }
        start()
    }

    val mode = rig.open(
        state,
        listOf(StandInHead(head.address.port, up = headUp)),
        configured(rig.config.copy(limits = limits)),
    )

    fun close() {
        rig.close()
        head.stop(0)
    }

    private fun quoted(text: String): String = JsonPrimitive(text).toString()

    /** A key issued to [person]. */
    fun keyFor(person: String): String = rig.keyFor(person)

    /** Imports an existing key hash for [person] under [prefix]. */
    fun importKey(person: String, prefix: String, digest: String) {
        val body = buildJsonObject {
            put("person", person)
            put("prefix", prefix)
            put("hash", digest)
        }
        assertTrue(runBlocking { mode.keyApi.importKey(body) } is ServerAnswer.Done)
    }

    /** Sets the upstream [person]'s turns prefer, as `splice server person set --upstream` does. */
    fun prefer(person: String, upstream: String) {
        runBlocking { mode.personApi.set(person, buildJsonObject { put("upstream", upstream) }) }
    }

    /** `/claude-team/v1/<path>` as an OpenAI-style client asks it, a POST when it has a [body]: its key, when it has
     *  one, as a bearer, and [extra], the headers of the caller's own. */
    private fun request(path: String, key: String?, body: String?, extra: ClientHeaders = emptyList()): HttpRequest =
        rooted("/claude-team/v1/$path", key, body, extra, if (body == null) "GET" else "POST")

    /** [method] [path], [path] beginning at the listener's root: a JSON request with [key] as a bearer when there is
     *  one, [body] when one is given, and [extra] after them, in the order the caller gave them. */
    private fun rooted(path: String, key: String?, body: String?, extra: ClientHeaders, method: String): HttpRequest {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, publisher)
            .header("Content-Type", "application/json")
        key?.let { request.header("Authorization", "Bearer $it") }
        extra.forEach { (name, value) -> request.header(name, value) }
        return request.build()
    }

    /** A chat completion asked with [body], and its whole answer. */
    fun chat(key: String?, body: String, query: String = "", extra: ClientHeaders = emptyList()): HttpResponse<String> =
        http.send(request("chat/completions$query", key, body, extra), HttpResponse.BodyHandlers.ofString())

    /** A chat completion sent without waiting for its answer. */
    fun chatLater(key: String, body: String): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(request("chat/completions", key, body), HttpResponse.BodyHandlers.ofString())

    /** A chat completion sent without waiting for its answer, whose body is then read as it comes (Hearing). */
    fun chatHeard(key: String, body: String): CompletableFuture<HttpResponse<InputStream>> =
        http.sendAsync(request("chat/completions", key, body), HttpResponse.BodyHandlers.ofInputStream())

    /** A streamed chat completion's `data:` lines, each with the milliseconds since its headers came. */
    fun stream(key: String, body: String, extra: ClientHeaders = emptyList()): List<Pair<Long, String>> {
        val answer = http.send(request("chat/completions", key, body, extra), HttpResponse.BodyHandlers.ofLines())
        val began = System.nanoTime()
        return answer.body().filter { it.startsWith("data:") }
            .map { (System.nanoTime() - began) / NANOS_PER_MS to it }.toList()
    }

    /** The models list, asked with [extra] as headers of the caller's own. */
    fun models(key: String?, vararg extra: Pair<String, String>): HttpResponse<String> =
        http.send(request("models", key, body = null, extra.toList()), HttpResponse.BodyHandlers.ofString())

    /** The lookup of the one model [id] names, asked with [extra] as headers of the caller's own. */
    fun model(key: String?, id: String, vararg extra: Pair<String, String>): HttpResponse<String> =
        http.send(request("models/$id", key, body = null, extra.toList()), HttpResponse.BodyHandlers.ofString())

    /** [method] [path] on the listener, [path] beginning at its root, with [key] as a bearer when there is one, [body]
     *  when one is given, and [extra] as headers of the caller's own. */
    fun ask(
        path: String,
        key: String?,
        body: String? = null,
        extra: ClientHeaders = emptyList(),
        method: String = if (body == null) "GET" else "POST",
    ): HttpResponse<String> = http.send(rooted(path, key, body, extra, method), HttpResponse.BodyHandlers.ofString())

    /** A turn on the Messages route, as Claude Code sends one. */
    fun turn(key: String): HttpResponse<String> =
        http.send(request("messages", key, """{"model":"m","messages":[]}"""), HttpResponse.BodyHandlers.ofString())

    /** Waits until [met], for the time a relay on loopback takes to notice what a test just did. */
    fun await(what: String, met: () -> Boolean) {
        val deadline = System.nanoTime() + AWAIT_SECONDS * NANOS_PER_MS * MS_PER_SECOND
        while (!met()) {
            check(System.nanoTime() < deadline) { "never happened: $what" }
            LockSupport.parkNanos(AWAIT_STEP_MS * NANOS_PER_MS)
        }
    }
}

/** One test's scripted server in the provider's place, and server mode over `claude-team` in front of it. A test
 *  opens the server with [serve] and stops both from its `@AfterEach` with [stop], so they stop when it fails too. */
internal class BoxFixture {
    val box = ScriptedBox("box")
    private var opened: OpenAiRig? = null

    /** Server mode in [state], whose provider speaks openai-chat on [box], with its silences waited out on [waiter]
     *  and its `[server]` as [configured] sets it, and one person's key. */
    fun serve(
        state: Path,
        waiter: Waiter = ProcessWaiter(),
        configured: (ServerConfig) -> ServerConfig = { it },
    ): Pair<OpenAiRig, String> {
        val upstreams = object : HeadUpstreams {
            override fun chat(head: String): ChatServer? = BoxServer(box.base).takeIf { head == "team" }
        }
        val rig = OpenAiRig(state, upstreams, waiter = waiter, configured = configured).also { opened = it }
        return rig to rig.keyFor("ola@example.com")
    }

    fun stop() {
        opened?.close()
        box.stop()
    }
}

/** Headers a client sends of its own, beside its key and its body's type. */
internal typealias ClientHeaders = List<Pair<String, String>>

/** The error [said], as a body or as the data of a stream's event, which must be one the server says in OpenAI's
 *  shape: one `error` object and nothing beside it, with the fields OpenAI's API gives one, in the server's name. */
internal fun openAiError(said: String): JsonObject {
    val body = Json.parseToJsonElement(said).jsonObject
    assertEquals(setOf("error"), body.keys, said)
    val error = body.getValue("error").jsonObject
    assertEquals(setOf("message", "type", "param", "code"), error.keys, said)
    assertTrue(error.getValue("message").jsonPrimitive.content.startsWith("splice server: "), said)
    return error
}

internal const val BOX_KEY = "box-key-never-a-persons"

// The provider server's list: a model as OpenAI's API lists one, and one the way some servers do, its id an
// `org/name` and its entry without the `object` field.
internal const val TEAM_MODEL = """{"id":"team-model","object":"model","owned_by":"box"}"""
internal const val BOX_MODELS =
    """{"object":"list","data":[$TEAM_MODEL,{"id":"team/coder-32b","owned_by":"box"}]}"""

// The door's catalog of the provider `box`, as the daemon lists it on the OpenAI route: each row by the id a completion
// sends on, in Anthropic's list shape and OpenAI's at once (ModelListWire).
internal const val CATALOG_MODEL = """{"id":"team-model","display_name":"Team Model","type":"model",""" +
    """"object":"model","created":1795046400,"created_at":"2026-11-19T00:00:00Z","owned_by":"box"}"""
internal const val CATALOG_CODER = """{"id":"team/coder-32b","display_name":"Coder 32B","type":"model",""" +
    """"object":"model","created":1795046400,"created_at":"2026-11-19T00:00:00Z","owned_by":"box"}"""
internal val catalogRows: List<JsonObject> =
    listOf(CATALOG_MODEL, CATALOG_CODER).map { Json.parseToJsonElement(it).jsonObject }

internal const val HEAD_MODELS = """{"data":[{"type":"model","id":"claude-team--team-model"}],"has_more":false}"""
internal const val HEAD_NO_ROUTE = """{"type":"error","error":{"type":"not_found_error","message":"head: no route"}}"""

// What the head sends beside every answer, for its client.
internal const val HEAD_REQUEST_ID = "req-head-1"

internal const val CHAT = """{"model":"team-model","messages":[{"role":"user","content":"hi"}]}"""
internal const val STREAMED_CHAT =
    """{"model":"team-model","stream":true,"messages":[{"role":"user","content":"hi"}]}"""

// What the catalog's stand-in says to a turn or a list on the team's door, which it does not serve.
internal const val NO_TEAM_DOOR = "this test's door serves no turn"

// A scripted server's own error: its name, and the status it refuses with.
private const val OWN_ERROR = """{"error":{"message":"%s says %d"}}"""

// What every completion a scripted server answers whole says it used.
private const val BOX_USAGE = """"usage":{"prompt_tokens":7}"""

internal const val WORD_EVENT = """data: {"choices":[{"index":0,"delta":{"content":"hi"}}]}"""
internal const val ROLE_EVENT = """data: {"choices":[{"index":0,"delta":{"role":"assistant","content":""}}]}"""
internal const val USAGE_EVENT = """data: {"choices":[],"usage":{"prompt_tokens":7}}"""
internal const val DONE_EVENT = "data: [DONE]"

private const val NANOS_PER_MS = 1_000_000L
private const val MS_PER_SECOND = 1_000L
private const val GATE_SECONDS = 20L
private const val AWAIT_SECONDS = 10L
private const val AWAIT_STEP_MS = 20L

// More than any scripted stream sends.
private const val CUT_STREAM_LENGTH = 1_000_000L
