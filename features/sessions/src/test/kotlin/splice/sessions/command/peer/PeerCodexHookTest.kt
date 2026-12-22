// NEW: Oct 27, 2026. Codex runs `splice peer codex attach|detach` as a hook and passes the thread as
// `session_id` on stdin (codex-rs/hooks/src/schema.rs, rust-v0.159.0). Exit 2 blocks the turn, and any
// stdout is context or a decision. The payload, a missing id, and a daemon that cannot be reached
// each leave with some other status and an empty stdout.
package splice.sessions.command.peer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.daemonclient.command.VerbExit
import splice.sessions.command.hook.StdinKind
import splice.sessions.command.hook.StreamTerminal
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class PeerCodexHookTest {

    @Test
    fun `a pipe is not a terminal and a pts device is`() {
        assertFalse(StdinKind.terminal("pipe:[18421]"))
        assertFalse(StdinKind.terminal("socket:[9]"))
        assertFalse(StdinKind.terminal("/dev/null"))
        assertTrue(StdinKind.terminal("/dev/pts/4"))
        assertTrue(StdinKind.terminal("/dev/tty"))
    }

    @Test
    fun `stdin payloads name the thread and cwd and write nothing`(@TempDir dir: Path) {
        val hits = mutableListOf<Hit>()
        withDaemon(dir, handler = { exchange ->
            hits += Hit(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestURI.query,
                exchange.requestBody.readBytes().decodeToString(),
            )
            if (exchange.requestMethod == "DELETE") "{}".encodeToByteArray() else ATTACHED.encodeToByteArray()
        }) { env ->
            val prompt = hook(USER_PROMPT, extra = promptFields, prompt = "line\nwith \"quotes\"")
            val started = hook(SESSION_START, cwd = OTHER, extra = mapOf("source" to "startup"))
            assertQuiet(run(verb(ATTACH), prompt, env))
            assertQuiet(run(verb(ATTACH, "--json"), started, env))
            assertQuiet(run(verb(DETACH), hook(SESSION_END, extra = mapOf("reason" to "other")), env))
        }
        val posts = hits.filter { it.method == "POST" }
        val deleted = hits.single { it.method == "DELETE" }
        assertEquals(2, posts.size)
        posts.forEach { hit ->
            assertEquals(CODEX_PATH, hit.path)
            assertEquals(THREAD, field(hit.body, "thread"))
        }
        assertEquals(absolute(CWD), field(posts[0].body, "cwd"))
        assertEquals(absolute(OTHER), field(posts[1].body, "cwd"))
        assertEquals("/api/peers/codex/$THREAD", deleted.path)
        assertEquals("purge=false", deleted.query)
    }

    @Test
    fun `blank CODEX_HOME attaches to the injected home and never the working directory`(@TempDir dir: Path) {
        val codex = Files.createDirectories(dir.resolve("my home/.codex"))
        val attached = mutableListOf<String?>()
        withDaemon(dir, handler = { exchange ->
            attached += field(exchange.requestBody.readBytes().decodeToString(), "home")
            ATTACHED.encodeToByteArray()
        }) { env ->
            val own = env + ("HOME" to codex.parent.toString())
            assertQuiet(run(verb(ATTACH), hook(SESSION_START), own))
            for (blank in listOf("", "  ")) {
                assertQuiet(run(verb(ATTACH), hook(SESSION_START), own + (CODEX_HOME_VAR to blank)))
            }
            val invalid = run(verb(ATTACH, "--codex-home", ""), hook(SESSION_START), own)
            assertEquals(VerbExit.REFUSED, invalid.code)
        }
        assertEquals(listOf(codex, codex, codex).map { it.toString() }, attached)
    }

    // A hook line with no --codex-home attaches the thread to the home its own Codex process runs in, $CODEX_HOME, so
    // two homes that share one hooks.json each reach their own app-server.
    @Test
    fun `an attach with no --codex-home names the home in CODEX_HOME, and the flag wins over it`(@TempDir dir: Path) {
        val hits = mutableListOf<Hit>()
        withDaemon(dir, handler = { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            hits += Hit(exchange.requestMethod, exchange.requestURI.path, null, body)
            ATTACHED.encodeToByteArray()
        }) { env ->
            val own = env + (CODEX_HOME_VAR to RECOVERY_HOME)
            assertQuiet(run(verb(ATTACH), hook(SESSION_START), own))
            assertQuiet(run(verb(ATTACH, "--codex-home", FLAG_HOME), hook(SESSION_START), own))
        }
        assertEquals(listOf(absolute(RECOVERY_HOME), absolute(FLAG_HOME)), hits.map { field(it.body, "home") })
    }

    @Test
    fun `a missing id is a no-op and never usage`(@TempDir dir: Path) {
        val env = daemonEnv(dir, closedPort())
        val absent = run(verb(ATTACH), hook(USER_PROMPT, session = null), env)
        val empty = run(verb(DETACH), "", env)
        val garbage = run(verb(ATTACH), "not json", env)
        val foreign = run(verb(ATTACH), hook(USER_PROMPT, session = "thr_123"), env)
        listOf(absent, empty, garbage, foreign).forEach { ran ->
            assertEquals(VerbExit.DONE, ran.code)
            assertEquals("", ran.out)
            assertFalse(ran.err.contains(USAGE), ran.err)
        }
        assertTrue(absent.err.contains("no session id"), absent.err)
        assertFalse(absent.err.contains("Codex"), "stderr must stay harness-neutral: ${absent.err}")
    }

    @Test
    fun `camelCase hook payloads with hookEventName and conversationId are parsed identically`(@TempDir dir: Path) {
        val hits = mutableListOf<Hit>()
        withDaemon(dir, handler = { exchange ->
            hits += Hit(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestURI.query,
                exchange.requestBody.readBytes().decodeToString(),
            )
            if (exchange.requestMethod == "DELETE") "{}".encodeToByteArray() else ATTACHED.encodeToByteArray()
        }) { env ->
            val camelStart = buildJsonObject {
                put("hookEventName", SESSION_START)
                put("conversationId", THREAD)
                put("cwd", OTHER)
            }.toString()
            val camelEnd = buildJsonObject {
                put("hookEventName", SESSION_END)
                put("conversationId", THREAD)
                put("cwd", OTHER)
            }.toString()
            assertQuiet(run(verb(ATTACH), camelStart, env))
            assertQuiet(run(verb(DETACH), camelEnd, env))
        }
        val post = hits.single { it.method == "POST" }
        assertEquals(THREAD, field(post.body, "thread"))
        assertEquals(absolute(OTHER), field(post.body, "cwd"))
        assertEquals("/api/peers/codex/$THREAD", hits.single { it.method == "DELETE" }.path)
    }

    @Test
    fun `a hook whose daemon is down does not exit 2`(@TempDir dir: Path) {
        val env = daemonEnv(dir, closedPort())
        val attach = run(verb(ATTACH), hook(USER_PROMPT), env)
        val detach = run(verb(DETACH), hook(SESSION_END), env)
        assertEquals(VerbExit.UNREACHABLE, attach.code)
        assertEquals(VerbExit.UNREACHABLE, detach.code)
        assertEquals("", attach.out)
        assertEquals("", detach.out)
        assertTrue(attach.err.contains("not answering"), attach.err)
        assertTrue(detach.err.contains("not answering"), detach.err)
    }

    @Test
    fun `a refusal and bad flags do not exit 2`(@TempDir dir: Path) {
        withDaemon(dir, status = HttpStatus.NOT_FOUND, handler = { exchange ->
            val _ = exchange.requestBody.readBytes()
            """{"error":"no such peer"}""".encodeToByteArray()
        }) { env ->
            val attach = run(verb(ATTACH), hook(USER_PROMPT), env)
            val detach = run(verb(DETACH), hook(SESSION_END), env)
            assertEquals(VerbExit.REFUSED, attach.code)
            assertEquals(VerbExit.REFUSED, detach.code)
            assertEquals("", attach.out)
            assertEquals("", detach.out)
            assertTrue(attach.err.contains(HttpStatus.NOT_FOUND.toString()), attach.err)
        }
        val flags = run(verb(ATTACH, "--nope"), hook(USER_PROMPT), daemonEnv(dir, closedPort()))
        assertEquals(VerbExit.REFUSED, flags.code)
        assertEquals("", flags.out)
        assertFalse(flags.err.contains(USAGE), flags.err)
    }

    @Test
    fun `an operator at a terminal with no thread gets usage and stdin stays unread`() {
        var read = false
        val stdout = StringBuilder()
        val err = StringBuilder()
        val code = runBlocking {
            PeerCommand(
                out = TerminalOutput { stdout.appendLine(it) },
                err = TerminalOutput { err.appendLine(it) },
                env = EnvReader { null },
                stdin = PeerStdin {
                    read = true
                    ""
                },
                terminal = StreamTerminal { true },
            ).run(verb(ATTACH))
        }
        assertEquals(VerbExit.BAD_USAGE, code)
        assertEquals("", stdout.toString())
        assertFalse(read)
        assertTrue(err.toString().contains("usage: splice peer"), err.toString())
    }

    @Test
    fun `hook at a terminal leaves the session alone and reads no stdin`() {
        var read = false
        val err = StringBuilder()
        val code = runBlocking {
            PeerCommand(
                out = TerminalOutput { error("a hook must not write stdout") },
                err = TerminalOutput { err.appendLine(it) },
                env = EnvReader { null },
                stdin = PeerStdin {
                    read = true
                    ""
                },
                terminal = StreamTerminal { true },
            ).run(verb(ATTACH, "--hook"))
        }
        assertEquals(VerbExit.DONE, code)
        assertFalse(read)
        assertTrue(err.toString().contains("no session id"), err.toString())
        assertFalse(err.toString().contains("Codex"), err.toString())
    }

    @Test
    fun `an argument and --cwd win over the payload and stdout stays empty`(@TempDir dir: Path) {
        val hits = mutableListOf<Hit>()
        withDaemon(dir, handler = { exchange ->
            hits += Hit(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestURI.query,
                exchange.requestBody.readBytes().decodeToString(),
            )
            "{}".encodeToByteArray()
        }) { env ->
            val args = verb(ATTACH, OTHER_THREAD, "--cwd", FLAG_CWD, "--peer-name", "research")
            assertQuiet(run(args, hook(USER_PROMPT), env))
        }
        val body = hits.single().body
        assertEquals(OTHER_THREAD, field(body, "thread"))
        assertEquals(absolute(FLAG_CWD), field(body, "cwd"))
        assertEquals("research", field(body, "peerName"))
    }
}

private fun assertQuiet(ran: Ran) {
    assertEquals(VerbExit.DONE, ran.code, ran.err)
    assertEquals("", ran.out)
    assertEquals("", ran.err)
}

private fun hook(
    event: String,
    session: String? = THREAD,
    cwd: String? = CWD,
    extra: Map<String, String> = emptyMap(),
    prompt: String? = null,
): String = buildJsonObject {
    if (session != null) put("session_id", session)
    put("transcript_path", JsonNull)
    if (cwd != null) put("cwd", cwd)
    put("hook_event_name", event)
    extra.forEach { (key, value) -> put(key, value) }
    if (prompt != null) put("prompt", prompt)
}.toString()

private fun run(args: List<String>, stdin: String, env: Map<String, String>): Ran {
    val out = StringBuilder()
    val err = StringBuilder()
    val code = runBlocking {
        PeerCommand(
            out = TerminalOutput { out.appendLine(it) },
            err = TerminalOutput { err.appendLine(it) },
            env = EnvReader { env[it] },
            stdin = PeerStdin { stdin },
            terminal = StreamTerminal { false },
        ).run(args)
    }
    return Ran(code, out.toString(), err.toString())
}

private fun withDaemon(
    dir: Path,
    status: Int = HttpStatus.OK,
    handler: (HttpExchange) -> ByteArray,
    block: (Map<String, String>) -> Unit,
) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
        val body = handler(exchange)
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        block(daemonEnv(dir, server.address.port))
    } finally {
        server.stop(0)
    }
}

private fun verb(name: String, vararg rest: String): List<String> = listOf(CODEX, name, *rest)

private fun field(body: String, key: String): String? =
    JsonScalars.str(JsonScalars.objectOrNull(json, body), key)

private fun absolute(path: String): String = Path.of(path).toAbsolutePath().normalize().toString()

private fun closedPort(): Int = TestPorts.reserve()

private fun daemonEnv(dir: Path, port: Int): Map<String, String> {
    val state = Files.createDirectories(dir.resolve("state"))
    Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
    val config = dir.resolve("splice.toml")
    Files.writeString(config, "[daemon]\nstate_dir = \"${state.toAbsolutePath()}\"\n")
    return mapOf(
        "SPLICE_CONFIG" to config.toAbsolutePath().toString(),
        "SPLICE_CONTROL_PORT" to port.toString(),
        "SPLICE_STATE_DIR" to state.toAbsolutePath().toString(),
    )
}

private data class Ran(val code: Int, val out: String, val err: String)

private data class Hit(val method: String, val path: String, val query: String?, val body: String)

private val json: Json = Json { ignoreUnknownKeys = true }

private val promptFields: Map<String, String> = mapOf(
    "turn_id" to "turn-1",
    "model" to "gpt-5.1-codex",
    "permission_mode" to "default",
)

private const val CODEX: String = "codex"
private const val ATTACH: String = "attach"
private const val DETACH: String = "detach"
private const val USER_PROMPT: String = "UserPromptSubmit"
private const val SESSION_START: String = "SessionStart"
private const val SESSION_END: String = "SessionEnd"
private const val USAGE: String = "usage:"
private const val CODEX_PATH: String = "/api/peers/codex"
private const val FLAG_CWD: String = "/from/flag"
private const val CODEX_HOME_VAR: String = "CODEX_HOME"
private const val RECOVERY_HOME: String = "/homes/recovery"
private const val FLAG_HOME: String = "/homes/flag"
private const val THREAD: String = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"
private const val ATTACHED: String = """{"name":"codex-$THREAD","sessionId":"$THREAD"}"""
private const val OTHER_THREAD: String = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e60"
private const val CWD: String = "/work/repo"
private const val OTHER: String = "/work/other"
