package splice.app.gym

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import splice.app.Daemon
import splice.app.cli.server.ServerCommand
import splice.app.control.mount.ConsoleKey
import splice.app.desktop.setup.DesktopManagedPolicy
import splice.core.config.MgmtKey
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

internal const val API = "/api/gym/requests/v1/episodes"
internal const val PERSON = "observer@example.invalid"
internal const val ADMIN = "admin@example.invalid"
internal const val PLAIN_ADMIN = "gym-admin"
internal const val CHAT_PATH = "/box/v1/chat/completions"
internal const val CHAT_BODY = """{"model":"team-model","messages":[{"role":"user","content":"prompt-sentinel"}]}"""
private const val BILL =
    """"usage":{"prompt_tokens":8,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":3}}"""
private const val DELTA = """{"choices":[{"index":0,"delta":{"role":"assistant","content":"answer-sentinel"}}]}"""
private const val STOP = """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
private const val MODELS = """{"object":"list","data":[{"id":"team-model","object":"model","owned_by":"box"}]}"""

internal class GymServer(private val home: Path, private val firstMember: String? = null) {
    val control = TestPorts.reserve()
    val listen = TestPorts.reserve()
    private val paths = StatePaths(baseOverride = home.resolve("state"), envReader = EnvReader { null })
    val mgmt = MgmtKey(paths).get()
    val console = ConsoleKey(MgmtKey(paths)).get()
    val client: HttpClient = HttpClient.newHttpClient()
    lateinit var key: String
    lateinit var adminKey: String
    private val config = home.resolve("splice.toml")
    val launcher: Process = ProcessBuilder("sleep", "180").start()
    val wires = CopyOnWriteArrayList<String>()
    val logs = CopyOnWriteArrayList<String>()
    val throttle = AtomicBoolean()
    val toolNext = AtomicBoolean()
    var usage = BILL
    var cutoff = false
    var empty = false
    var beforeAnswer: () -> Unit = {}

    private val box = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use(::answer) }
    }

    fun run(test: GymServer.() -> Unit) {
        try {
            box.start()
            UserHome.within(home) {
                DesktopManagedPolicy.within(home.resolve("managed.json")) { started(test) }
            }
        } finally {
            box.stop(0)
            launcher.destroyForcibly().waitFor()
            client.close()
        }
    }

    private fun started(test: GymServer.() -> Unit) {
        Files.writeString(config, topology())
        val daemon = Daemon(
            topology = TopologyLoader.parse(Files.readString(config)),
            statePaths = paths,
            log = { logs.add(it) },
            topologyPath = config,
        )
        runBlocking { daemon.start() }
        try {
            awaitListening(control, listen)
            key = mint(PERSON)
            adminKey = mint(ADMIN)
            test()
        } finally {
            runBlocking { daemon.stop() }
        }
    }

    fun mint(person: String): String {
        val vars = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "${paths.stateDir}", "HOME" to "$home")
        val printed = StringBuilder()
        val cli = ServerCommand(TerminalOutput { printed.appendLine(it) }, TerminalOutput {}, EnvReader { vars[it] })
        assertEquals(0, cli.run(listOf("key", "create", "--person", person)))
        return printed.lines().first()
    }

    fun serviceKey(): String {
        val form = """{"person":"service@example.invalid","kind":"service","allowed_targets":["$PERSON"]}"""
        val issued = send(request("/server/api/keys", adminKey, listen), form, 201)
        return Json.parseToJsonElement(issued).jsonObject.text("key")
    }

    private fun topology(): String {
        val file = Files.writeString(home.resolve("provider.key"), "provider-token-sentinel")
        val url = "http://127.0.0.1:${box.address.port}/v1"
        val servers = if (firstMember == null) {
            """base_url = "$url""""
        } else {
            """upstreams = [{name="first",url="$firstMember"}, {name="second",url="$url"}]"""
        }
        return """
            [daemon]
            control_port = $control
            [server]
            listen = "127.0.0.1:$listen"
            commands = ["box"]
            admins = ["$ADMIN", "$PLAIN_ADMIN"]
            [providers.box]
            dialect = "openai-chat"
            $servers
            health_seconds = 300
            local = false
            auth = { kind = "api-key", file = "$file" }
            pinned_model = "team-model"
            [[providers.box.models]]
            id = "team-model"
            label = "team-model"
            context_window = 131072
        """.trimIndent()
    }

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.bufferedReader().readText()
        if (exchange.requestURI.path.endsWith("/models")) return respond(exchange, 200, MODELS)
        if (exchange.requestURI.path.endsWith("/health")) return respond(exchange, 200, """{"status":"ok"}""")
        wires += exchange.requestHeaders.entries.joinToString() + body
        beforeAnswer()
        if (throttle.getAndSet(false)) {
            exchange.responseHeaders.add("Retry-After", "1")
            return respond(exchange, 429, """{"error":{"message":"error-sentinel","type":"rate_limit_error"}}""")
        }
        val bill = usage.takeIf(String::isNotEmpty)
        val stream = Json.parseToJsonElement(body).jsonObject["stream"].toString() == "true"
        if (toolNext.getAndSet(false)) {
            toolAnswer(exchange, stream)
        } else if (stream) {
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            val measured = bill?.let { """{"choices":[],$it}""" }
            val frames = listOfNotNull(DELTA, STOP, measured, "[DONE]".takeUnless { cutoff })
            respond(exchange, 200, frames.joinToString("") { "data: $it\n\n" })
        } else {
            val content = if (empty) "" else "answer-sentinel"
            val choices = """"choices":[{"index":0,"message":{"role":"assistant","content":"$content"}}]"""
            respond(exchange, 200, listOfNotNull(choices, bill).joinToString(",", "{", "}"))
        }
    }

    private fun toolAnswer(exchange: HttpExchange, stream: Boolean) {
        val function = """{"name":"private_action","arguments":"{}"}"""
        val call = """{"index":0,"id":"call-sentinel","type":"function","function":$function}"""
        val message = """{"role":"assistant","tool_calls":[$call]}"""
        val end = """"finish_reason":"tool_calls""""
        if (stream) {
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            val start = """{"choices":[{"index":0,"delta":$message}]}"""
            val stop = """{"choices":[{"index":0,"delta":{},$end}]}"""
            val frames = listOf(start, stop, """{"choices":[],$BILL}""", "[DONE]")
            respond(exchange, 200, frames.joinToString("") { "data: $it\n\n" })
        } else {
            respond(exchange, 200, """{"choices":[{"index":0,"message":$message,$end}],$BILL}""")
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.putIfAbsent("Content-Type", listOf("application/json"))
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    fun request(path: String, token: String = mgmt, port: Int = control): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")

    fun send(builder: HttpRequest.Builder, body: String? = null, status: Int = 200): String {
        if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body))
        val answer = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(status, answer.statusCode())
        return answer.body()
    }

    fun enroll(body: String): JsonObject =
        Json.parseToJsonElement(send(request(API), body, 201)).jsonObject

    fun launch(modsOff: String = ""): JsonObject {
        val cwd = URLEncoder.encode(home.toString(), Charsets.UTF_8)
        val form = "cwd=$cwd&launch=${launcher.pid()}&label=role%3Dtest&modsOff=$modsOff"
        val call = request("/launch/claude").setHeader("Content-Type", "application/x-www-form-urlencoded")
        return Json.parseToJsonElement(send(call, form)).jsonObject.getValue("env").jsonObject
    }
}

internal class GymClient(
    private val server: GymServer,
    private val ingress: String = "native_chat",
    private val capacity: Int = 1024,
) {
    val run = UUID.randomUUID().toString()
    val id = UUID.randomUUID().toString()
    val session = UUID.randomUUID().toString()
    val owner = UUID.randomUUID().toString()
    val path = "$API/$id"
    val form: String get() {
        val pid = server.launcher.pid()
        val common = """"run_id":"$run","episode_id":"$id","ingress":"$ingress","launcher_pid":$pid"""
        val binding = when (ingress) {
            "messages" -> ""","session_id":"$session""""
            "native_chat" ->
                ""","session_id":"$session","launch_owner":"$owner","command":"box",""" +
                    """"key_id":"${server.key.substringBeforeLast('_')}","person":"$PERSON""""
            else -> ""
        }
        return """{$common$binding,"queue_capacity":$capacity}"""
    }

    var proof = "forged-sentinel"

    fun enroll(): JsonObject = server.enroll(form).also { proof = it.text("proof") }

    fun native(attempt: Int = 1): HttpRequest.Builder =
        correlate(server.request(CHAT_PATH, server.key, server.listen), attempt)
            .header("x-splice-launch-owner", owner)
            .header("x-splice-session-id", session)

    fun correlate(builder: HttpRequest.Builder, attempt: Int = 1): HttpRequest.Builder = builder
        .header("X-Splice-Gym-Proof", proof)
        .header("X-Splice-Gym-Run-Id", run)
        .header("X-Splice-Gym-Episode-Id", id)
        .header("X-Splice-Gym-Decision", "1")
        .header("X-Splice-Gym-Attempt", attempt.toString())
        .header("X-Splice-Gym-Request-Id", UUID.randomUUID().toString())
        .header("X-Splice-Gym-Future", "future-sentinel")

    fun stream(): java.io.BufferedReader {
        val get = server.request("$path/stream").timeout(Duration.ofSeconds(5)).build()
        val reply = server.client.send(get, HttpResponse.BodyHandlers.ofInputStream())
        assertEquals(200, reply.statusCode())
        return reply.body().bufferedReader()
    }

    fun close(): List<JsonObject> {
        server.send(server.request("$path/close"), "")
        return GymDecoder.read(server.send(server.request("$path/stream")))
    }
}
