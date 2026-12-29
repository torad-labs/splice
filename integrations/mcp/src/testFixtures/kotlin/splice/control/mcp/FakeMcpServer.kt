// NEW: the scripted stdio MCP server McpHostTest and McpRoutesTest host, as a second JVM started from the
// test's own classpath. It was a python3 script written to a temp file, which made two JVM test suites
// depend on an interpreter the build does not otherwise need (the no-python wall).
package splice.control.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

private const val JSONRPC = "2.0"
private const val OVERFLOW_NOTIFICATIONS = 257
private const val STDERR_REPEATS = 10_000
private const val CRASH_CODE = 3

// why: past the 1 MiB that used to end the server, as a screenshot's base64 is.
private const val LARGE_ANSWER_CHARS = 2_097_152
private const val RELEASE_METHOD = "notifications/fake/release"
private const val CANCELLED_METHOD = "notifications/cancelled"
private const val METHOD = "method"

/** The calls that make the server ask its client something, and the method each asks. */
private val ASKS = mapOf("ping-me" to "ping", "roots-me" to "roots/list")

/** Answers initialize, lists one `echo` tool, echoes tools/call with its own pid, and misbehaves on demand by the
 *  call's `op`: `crash` halts the process, `stderr` floods stderr, `notify` and `overflow` emit notifications,
 *  `progress`/`late-progress` report progress, `ping-me` pings the client, `roots-me` asks it for roots, `large`
 *  answers with two million characters, `unanswered` never answers, as a server that keeps MCP's cancellation rule
 *  never answers a cancelled call, and `hold`, `slow` and `timeout-progress` keep the call in flight until the test
 *  releases it.
 *
 *  Held calls have no clock. A held call is released by an EVENT the test owns: a [RELEASE] notification posted
 *  through the host (counted, so one that arrives before the call is not lost), the host's own
 *  `notifications/cancelled` (the host's request timeout is production's clock, not the test's), or the end of
 *  stdin, which releases everything so a crashed test never strands the child. Lines that arrive while a call is
 *  held are answered after it, in order. With FAKE2 set the server ignores SIGTERM, so a host has to kill it. With
 *  [HUNG_LIST] set it never answers tools/list, and with [HELD_INITIALIZE] set it writes the file that names when it
 *  is asked to initialize, and never answers. The client's answer to an ask goes out again as a
 *  `notifications/message`. */
public object FakeMcpServer {

    /** A client notification, posted through the host, that releases one held call. */
    public const val RELEASE: String = """{"jsonrpc":"2.0","method":"$RELEASE_METHOD"}"""

    /** The env name that makes tools/list hang. */
    public const val HUNG_LIST: String = "FAKE_HUNG_LIST"

    /** The env name that makes initialize hang, holding the path of a file to write once it was asked. */
    public const val HELD_INITIALIZE: String = "FAKE_HELD_INITIALIZE"

    private val queued = ArrayDeque<String>()
    private var releases = 0
    private var listings = 0
    private val input: BufferedReader by lazy { System.`in`.bufferedReader() }

    /** The launcher-config entry that starts this server in a child JVM; [env] rides along as the
     *  entry's env. */
    public fun entry(env: Map<String, String> = emptyMap()): JsonObject = buildJsonObject {
        put("command", Path.of(System.getProperty("java.home"), "bin", "java").toString())
        put(
            "args",
            JsonArray(
                listOf(
                    "-XX:TieredStopAtLevel=1",
                    "-XX:+UseSerialGC",
                    "-cp",
                    System.getProperty("java.class.path"),
                    FakeMcpServer::class.java.name,
                ).map(::JsonPrimitive),
            ),
        )
        if (env.isNotEmpty()) put("env", JsonObject(env.mapValues { JsonPrimitive(it.value) }))
    }

    @JvmStatic
    public fun main(args: Array<String>) {
        check(args.isEmpty()) { "FakeMcpServer takes no arguments" }
        if (System.getenv("FAKE2") != null) {
            FakeMcpTermReceipts.hold()
            val received = AtomicBoolean()
            sun.misc.Signal.handle(sun.misc.Signal("TERM")) {
                if (received.compareAndSet(false, true)) FakeMcpTermReceipts.record()
            }
        }
        while (true) {
            val line = (queued.removeFirstOrNull() ?: input.readLine())?.trim() ?: break
            if (line.isNotEmpty()) dispatch(Json.parseToJsonElement(line).jsonObject)
        }
    }

    private fun dispatch(message: JsonObject) {
        if (message[METHOD]?.jsonPrimitive?.contentOrNull == RELEASE_METHOD) releases++ else handle(message)
    }

    private fun handle(message: JsonObject) {
        val method = message[METHOD]?.jsonPrimitive?.contentOrNull
        val id = message["id"]
        val params = message["params"]?.jsonObject
        when (method) {
            CANCELLED_METHOD -> send(
                notification("notifications/message") {
                    put("level", "info")
                    put("data", "cancelled=${params?.get("requestId")?.jsonPrimitive?.content}")
                },
            )
            "initialize" -> initialize(id)
            "tools/list" -> if (System.getenv(HUNG_LIST) == null) send(listing(id))
            "tools/call" -> call(id, checkNotNull(params))
            null -> send(notification("notifications/message") { put("level", "info"); put("data", message) })
        }
    }

    private fun initialize(id: JsonElement?) {
        val held = System.getenv(HELD_INITIALIZE)
        if (held != null) {
            Files.writeString(Path.of(held), "asked")
            return
        }
        send(
            reply(
                id,
                buildJsonObject {
                    put("protocolVersion", "2025-11-25")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject { }) })
                    put("serverInfo", buildJsonObject { put("name", "fake"); put("version", "1") })
                },
            ),
        )
    }

    private fun listing(id: JsonElement?) = reply(
        id,
        buildJsonObject {
            put("tools", JsonArray(listOf(echoTool())))
            // How many times THIS process was asked: a host that caches shows the same number twice.
            put("listing", ++listings)
        },
    )

    private fun echoTool() = buildJsonObject {
        put("name", "echo")
        put("inputSchema", buildJsonObject { put("type", "object") })
    }

    private fun call(id: JsonElement?, params: JsonObject) {
        val args = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
        val op = args["op"]?.jsonPrimitive?.contentOrNull
        if (op == "unanswered") return started(args)
        val token = params["_meta"]?.jsonObject?.get("progressToken") ?: JsonNull
        misbehave(op, id, args, token)
        ASKS[op]?.let { asked ->
            send(buildJsonObject { put("jsonrpc", JSONRPC); put("id", "srv-1"); put(METHOD, asked) })
        }
        val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        send(reply(id, echoResult(if (op == "large") "x".repeat(LARGE_ANSWER_CHARS) else text)))
        if (op == "late-progress" || op == "timeout-progress") send(progress(token, 2))
    }

    /** What [op] does before the call is answered. */
    private fun misbehave(op: String?, id: JsonElement?, args: JsonObject, token: JsonElement) {
        when (op) {
            "crash" -> Runtime.getRuntime().halt(CRASH_CODE)
            "hold" -> {
                started(args)
                awaitRelease(id)
            }
            "slow", "timeout-progress" -> awaitRelease(id)
            "stderr" -> System.err.run { print("synthetic-private-stderr ".repeat(STDERR_REPEATS)); flush() }
            "notify" -> send(notification("notifications/tools/list_changed"))
            "overflow" -> repeat(OVERFLOW_NOTIFICATIONS) {
                send(notification("notifications/resources/updated") { put("uri", "test://resource") })
            }
            "progress" -> send(progress(token, 1))
        }
    }

    private fun started(args: JsonObject) {
        Files.writeString(Path.of(args.getValue("text").jsonPrimitive.content), "started")
    }

    private fun echoResult(echoed: String) = buildJsonObject {
        put(
            "content",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "pid=${ProcessHandle.current().pid()} echo=$echoed")
                    },
                ),
            ),
        )
    }

    /** Blocks until a release is on hand: a [RELEASE] line, the host's cancel of call [id] (kept to be answered after
     *  this call), or the end of stdin. Every other line waits its turn in [queued]. */
    private fun awaitRelease(id: JsonElement?) {
        while (releases == 0) {
            val line = input.readLine()?.trim() ?: return
            if (line.isEmpty()) continue
            val message = Json.parseToJsonElement(line).jsonObject
            val method = message[METHOD]?.jsonPrimitive?.contentOrNull
            if (method != RELEASE_METHOD) queued.addLast(line)
            val cancelled = method == CANCELLED_METHOD && message["params"]?.jsonObject?.get("requestId") == id
            if (method == RELEASE_METHOD || cancelled) releases++
        }
        releases--
    }

    private fun progress(token: JsonElement, value: Int) = notification("notifications/progress") {
        put("progressToken", token)
        put("progress", value)
    }

    private fun notification(method: String, params: (JsonObjectBuilder.() -> Unit)? = null) = buildJsonObject {
        put("jsonrpc", JSONRPC)
        put(METHOD, method)
        params?.let { put("params", buildJsonObject(it)) }
    }

    private fun reply(id: JsonElement?, result: JsonObject) =
        buildJsonObject { put("jsonrpc", JSONRPC); put("id", id ?: JsonNull); put("result", result) }.toString()

    private fun send(message: JsonObject) = send(message.toString())

    private fun send(line: String) {
        print(line + "\n")
        System.out.flush()
    }
}
