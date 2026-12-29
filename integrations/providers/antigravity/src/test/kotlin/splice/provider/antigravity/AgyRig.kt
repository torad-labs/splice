// A Desktop session run end to end against a scripted `agy acp` that logs every request it reads: the shared rig of
// the Desktop suites. [ScriptedAgy] answers each ACP method with a shell snippet, [AgyRig] runs DesktopAcp on it or on
// a script that answers line by line ([DesktopProcess] runs it in a process of its own), and [AgyDriver] is Desktop's
// side of the pipes.
package splice.provider.antigravity

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import splice.core.client.ClaudeProjectFolder
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.provider.antigravity.JsonFields.str
import splice.provider.antigravity.hooks.AcpSessionHooks
import splice.provider.antigravity.peer.DesktopPeerWiring
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** An agy whose answer to each ACP method is a shell snippet run with `$id` (the request's id) and `$l` (its line). */
internal class ScriptedAgy(
    val onNew: String = RIG_EMPTY_COMMANDS + "\n" + RIG_OPEN_NEW,
    val onResume: String = RIG_UNKNOWN,
    val turns: List<String> = listOf("""stop "${'$'}id" end_turn"""),
    val onInitialize: String = RIG_HELLO,
    val onCancel: String = "",
) {
    fun script(log: Path): String {
        val cases = turns.mapIndexed { idx, body -> "      ${idx + 1})\n$body\n        ;;" }.joinToString("\n")
        val updFn = """upd() { printf '{"jsonrpc":"2.0","method":"session/update",""" +
            """"params":{"sessionId":"s-1","update":%s}}\n' "${'$'}1"; }"""
        val stopFn = """stop() { printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"%s"}}\n'""" +
            """ "${'$'}1" "${'$'}2"; }"""
        val idSed = """s/^{"jsonrpc":"2.0","id":\([0-9][0-9]*\),"method":.*/\1/p"""
        val mSed = """s/^{"jsonrpc":"2.0",\("id":[0-9][0-9]*,\)\{0,1\}"method":"\([^"]*\)".*/\2/p"""
        val raw =
            """
            |LOG='$log'
            |DIR=${'$'}(dirname "${'$'}LOG")
            |say() { printf '%s\n' "${'$'}1"; }
            |$updFn
            |$stopFn
            |n=0
            |while IFS= read -r l; do
            |  printf '%s\n' "${'$'}l" >> "${'$'}LOG"
            |  id=${'$'}(printf '%s\n' "${'$'}l" | sed -n '$idSed')
            |  m=${'$'}(printf '%s\n' "${'$'}l" | sed -n '$mSed')
            |  case "${'$'}m" in
            |    initialize)
            |$onInitialize
            |      ;;
            |    session/new)
            |$onNew
            |      ;;
            |    session/resume)
            |$onResume
            |      ;;
            |    session/cancel)
            |$onCancel
            |      ;;
            |    session/prompt)
            |      n=${'$'}((n + 1))
            |      case "${'$'}n" in
            |$cases
            |      *) stop "${'$'}id" end_turn ;;
            |      esac
            |      ;;
            |    *) if [ -n "${'$'}id" ]; then say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":{}}'; fi ;;
            |  esac
            |done
            |"""
        return raw.trimMargin()
    }
}

/** A Desktop session in [tmp]: its home, its project folder, and every request its agy read. */
internal class AgyRig(private val tmp: Path) {
    val home: Path = tmp.resolve("home")
    val project: Path = tmp.resolve("work.dir")
    private val agyLog: Path = tmp.resolve("agy.jsonl")
    val logged = StringBuffer()

    /** The params of each [method] request agy read, in order. */
    fun asked(method: String): List<JsonObject> =
        if (!Files.exists(agyLog)) {
            emptyList()
        } else {
            Files.readAllLines(agyLog).filter(String::isNotBlank)
                .map { Json.parseToJsonElement(it).jsonObject }
                .filter { it.str("method") == method }
                .map { it.getValue("params").jsonObject }
        }

    fun transcriptFile(id: String): Path = home.resolve(".claude").resolve("projects")
        .resolve(ClaudeProjectFolder.of(project.toString())).resolve("$id.jsonl")

    /** Makes the session's folders and writes [agy]; the script to start. */
    fun lay(agy: ScriptedAgy): Path {
        Files.createDirectories(project)
        Files.createDirectories(home)
        return Files.writeString(tmp.resolve("agy.sh"), agy.script(agyLog))
    }

    fun run(
        agy: ScriptedAgy,
        extra: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        hooks: AcpSessionHooks = AcpSessionHooks(),
        peer: DesktopPeerWiring = DesktopPeerWiring(),
        drive: suspend AgyDriver.() -> Unit,
    ): SeenOut {
        val vars = mapOf("HOME" to home.toString()) + env
        val desktop = desktop(lay(agy), rigArgs + extra) { vars[it] }
        val driver = play({ stdin, stdout -> desktop.run(stdin, stdout, hooks, peer) }, RIG_DEADLINE_MS, drive)
        driver.drain()
        return SeenOut(driver.seen.toList(), driver.raw.toList())
    }

    /** Runs a session that must end well on an agy that plays [script] line by line; what Desktop received up to the
     *  last line [drive] waited for. */
    fun runScript(
        script: String,
        extra: List<String> = emptyList(),
        hooks: AcpSessionHooks = AcpSessionHooks(),
        deadlineMs: Long = RIG_DEADLINE_MS,
        drive: suspend AgyDriver.() -> Unit,
    ): List<JsonObject> {
        Files.createDirectories(project)
        val agent = Files.writeString(tmp.resolve("agent.sh"), script)
        val desktop = desktop(agent, rigArgs + extra) { name -> home.toString().takeIf { name == "HOME" } }
        val driver = play({ stdin, stdout -> desktop.run(stdin, stdout, hooks) }, deadlineMs, drive)
        assertEquals(0, runBlocking { driver.running.await() })
        return driver.seen
    }

    private fun desktop(script: Path, args: List<String>, env: EnvReader): DesktopAcp = DesktopAcp(
        args,
        project,
        env,
        Dispatchers.IO,
        LogSink { logged.append(it) },
        WallClock { RIG_CLOCK },
        listOf("sh", script.toString()),
    )

    /** Runs [session] on a driver's pipes until [drive] is done and the session has ended. */
    private fun play(
        session: suspend (InputStream, OutputStream) -> Int,
        deadlineMs: Long,
        drive: suspend AgyDriver.() -> Unit,
    ): AgyDriver {
        val toSession = PipedOutputStream()
        val stdin = PipedInputStream(toSession, RIG_PIPE_BYTES)
        val driver = AgyDriver(toSession)
        runBlocking {
            withTimeout(deadlineMs) {
                driver.running = async(Dispatchers.IO) { session(stdin, driver.stdout) }
                driver.drive()
                driver.close()
                driver.running.await()
            }
        }
        return driver
    }
}

/** Every line Desktop received, parsed and raw. */
internal data class SeenOut(val lines: List<JsonObject>, val raw: List<String>)

/** Desktop's side of the pipes: what it writes [toSession], and every line it has received. */
internal class AgyDriver(private val toSession: OutputStream) {
    private val ch = Channel<String>(Channel.UNLIMITED)
    val seen = mutableListOf<JsonObject>()
    val raw = mutableListOf<String>()
    lateinit var running: Deferred<Int>
    private var closed = false
    val stdout: OutputStream = object : OutputStream() {
        private val buf = ByteArrayOutputStream()
        override fun write(b: Int) {
            if (b != '\n'.code) {
                buf.write(b)
            } else {
                ch.trySend(buf.toString(Charsets.UTF_8))
                buf.reset()
            }
        }
    }

    fun send(line: String) {
        toSession.write((line + "\n").toByteArray())
        toSession.flush()
    }

    fun control(id: String, req: String) =
        send("""{"type":"control_request","request_id":"$id","request":$req}""")

    suspend fun next(pred: (JsonObject) -> Boolean): JsonObject {
        while (true) {
            val txt = ch.receive()
            raw += txt
            val obj = Json.parseToJsonElement(txt).jsonObject
            seen += obj
            if (pred(obj)) return obj
        }
    }

    suspend fun nextMcpMessage(): JsonObject = next { line ->
        line.str("type") == "control_request" &&
            (line["request"] as? JsonObject)?.str("subtype") == "mcp_message"
    }

    suspend fun answer(id: String): JsonObject = next { line ->
        line.str("type") == "control_response" && (line["response"] as? JsonObject)?.str("request_id") == id
    }.getValue("response").jsonObject

    suspend fun result(): JsonObject = next { it.str("type") == "result" }

    fun close() {
        if (!closed) {
            closed = true
            toSession.close()
        }
    }

    /** The session has written its last line: whoever waits for another fails at once. */
    fun ended() {
        ch.close()
    }

    fun drain() {
        while (true) {
            val txt = ch.tryReceive().getOrNull() ?: return
            raw += txt
            seen += Json.parseToJsonElement(txt).jsonObject
        }
    }
}

/** The `claude` command line Desktop starts a rig's session with. */
internal val rigArgs: List<String> = listOf(
    "--output-format",
    "stream-json",
    "--model=claude-antigravity--gem-4-neon",
    "--permission-mode=default",
    "--stands-in-for=/home/me/.config/Claude/claude-code/2.1.328/10f24c9cfcbf/claude",
)

internal const val RIG_SESSION_DATA =
    """{"sessionId":"s-1","modes":{"currentModeId":"default"},"configOptions":[""" +
        """{"id":"model","currentValue":"gemini-4-neon",""" +
        """"options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"}]}],""" +
        """"models":{"availableModels":[{"modelId":"gemini-4-neon-high"}]}}"""
private const val RIG_EMPTY_COMMANDS =
    """      upd '{"sessionUpdate":"available_commands_update","availableCommands":[]}'"""
internal const val RIG_OPEN_NEW = """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":$RIG_SESSION_DATA}'"""
internal const val RIG_HELLO = """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":{"protocolVersion":1}}'"""
internal const val RIG_UNKNOWN =
    """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"error":{"code":-32602,"message":"unknown"}}'"""
internal const val RIG_RESUMED = """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":$RIG_SESSION_DATA}'"""

internal const val RIG_DEADLINE_MS = 30_000L
internal const val RIG_PIPE_BYTES = 1 shl 16
internal const val RIG_CLOCK = 1_795_300_000_000L

/** A stdio MCP server as Desktop configures it, and the entry agy must be given for it. */
internal const val FILES =
    """"files":{"command":"/usr/local/bin/files-mcp","args":["--root","/w"],"env":{"T":"sekret-1"}}"""
internal const val FILES_ACP =
    """{"name":"files","command":"/usr/local/bin/files-mcp","args":["--root","/w"],""" +
        """"env":[{"name":"T","value":"sekret-1"}]}"""
