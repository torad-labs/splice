package splice.app.mods

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.e2e.AnthropicFrames
import splice.app.e2e.RecordingAnthropic
import splice.client.mcp.McpAccessKey
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LAUNCH_PROOF_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.testing.TestPorts
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.TurnKey
import splice.storage.io.AsyncFileIo
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ModSessionHandoverTest {
    @TempDir lateinit var root: Path

    @Test
    fun `a launched turn with no installed mods serves without creating a mod session ledger`() = isolated {
        val events = ModEventsTestRig(root)
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            val owner = daemon.launch(ProcessHandle.current().pid())
            daemon.turn("unobserved", owner)
            assertTrue(AsyncFileIo.drain())
            assertFalse(Files.exists(events.runner.paths.modsDir.resolve("sessions")))
        }
    }

    @Test
    fun `a background child holding stderr cannot keep the daemon from stopping`() = isolated {
        val events = ModEventsTestRig(root)
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            val child = daemon.installBackgroundChild()
            try {
                assertTrue(child.isAlive)
                withTimeout(6_000) { daemon.stop() }
                events.runner.eventually { true.takeUnless { child.isAlive } }
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        }
    }

    @Test
    fun `a successor serves while the old mod stops and restores its launch without a replay`() = isolated {
        val events = ModEventsTestRig(root)
        val launch = ProcessBuilder("/bin/sleep", "60").start()
        try {
            SessionDaemon(root, events).use { old ->
                old.start()
                old.install()
                val child = old.installBackgroundChild()
                try {
                    assertTrue(child.isAlive)
                    assertHandover(old, events, launch)
                    events.runner.eventually { true.takeUnless { child.isAlive } }
                } finally {
                    if (child.isAlive) child.destroyForcibly()
                }
            }
        } finally {
            launch.destroyForcibly().waitFor()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the successor serves a fresh turn while the predecessor finishes a tool effect once`() = isolated {
        val effects = root.resolve("effects")
        val applied = CompletableDeferred<Unit>()
        val release = CompletableFuture<Unit>()
        val worker = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        worker.createContext("/apply") { exchange ->
            exchange.use {
                val request = Json.parseToJsonElement(it.requestBody.readAllBytes().decodeToString()).jsonObject
                val session = request.getValue("session").jsonPrimitive.content
                Files.writeString(effects, "$session\n", CREATE, APPEND)
                applied.complete(Unit)
                release.get(30, TimeUnit.SECONDS)
                val result = """{"type":"result","text":"change committed"}""".toByteArray()
                it.sendResponseHeaders(200, result.size.toLong())
                it.responseBody.write(result)
            }
        }
        worker.start()
        val capability = """
            [capabilities.ledger]
            heads = ["claude"]
            call = "agent"
            worker = { kind = "http", url = "http://127.0.0.1:${worker.address.port}/apply" }
            tool = { name = "record", description = "Write an entry", input = { type = "object" } }
        """.trimIndent()
        try {
            SessionDaemon(root, ModEventsTestRig(root), capabilities = capability).use { old ->
                old.start()
                val owner = old.launch(ProcessHandle.current().pid())
                coroutineScope {
                    val first = async(Dispatchers.IO) { old.record(owner) }
                    try {
                        withTimeout(10_000) { applied.await() }
                        withTimeout(6_000) { old.retire() }
                        val finishing = async(Dispatchers.IO) { old.finish() }
                        old.successor().use { next ->
                            withTimeout(10_000) {
                                next.start()
                                next.turn("fresh", owner)
                            }
                            assertFalse(first.isCompleted, "the worker still holds the original result")
                            release.complete(Unit)
                            first.await()
                            finishing.await()
                            assertEquals(listOf("original"), Files.readAllLines(effects))
                        }
                    } finally {
                        release.complete(Unit)
                    }
                }
            }
        } finally {
            worker.stop(0)
        }
    }

    @Test
    fun `mods keep running while a hand-over waits for an MCP server that is slow to stop`() = isolated {
        val events = ModEventsTestRig(root)
        val verdict = root.resolve("mod-while-server-stopped")
        SessionDaemon(root, events).use { daemon ->
            val stopped = events.runner.paths.modsDir.resolve("data/steady/stopped")
            daemon.declareSlowServer(stopped, verdict)
            daemon.start()
            daemon.installSteady()
            daemon.reachSlowServer()

            daemon.retire()

            // the heads still take turns while the server stops, and a turn can call a mod's tool
            assertEquals("running", Files.readString(verdict).trim())
            events.runner.eventually { Unit.takeIf { Files.exists(stopped) } }
        }
    }

    @Test
    fun `retirement returns even while mod startup is blocked on a history read`() = isolated {
        val events = ModEventsTestRig(root)
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            daemon.install()
        }
        HeldModHistory(root, events).use { history ->
            SessionDaemon(root, events).use { daemon ->
                daemon.start()
                history.awaitRead()
                withTimeout(3_000) { daemon.retire() }
            }
        }
    }

    @Test
    fun `a real turn admitted before Bun starts reaches the recorder after recovery`() = isolated {
        val events = ModEventsTestRig(root)
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            daemon.install()
        }
        HeldModHistory(root, events).use { history ->
            SessionDaemon(root, events).use { daemon ->
                daemon.start()
                history.awaitRead()
                val owner = daemon.launch(ProcessHandle.current().pid())
                daemon.turn("early", owner)
                history.release()
                daemon.turn("early", owner)
                daemon.turn("barrier", owner)
                val received = events.through("recorder", "turn.complete", "barrier").filter { it.session == "early" }
                val edges = received.map { it.name }.filter { it == "session.start" || it.startsWith("turn.") }
                val turnEdges = listOf("turn.start", "turn.complete")
                assertEquals(listOf("session.start") + turnEdges + turnEdges, edges)
            }
        }
    }

    @Test
    fun `a session start staged during blocked history is counted when the daemon retires`() = isolated {
        val events = ModEventsTestRig(root)
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            daemon.install()
        }
        HeldModHistory(root, events).use { history ->
            SessionDaemon(root, events).use { old ->
                old.start()
                history.awaitRead()
                old.turn("staged", old.launch(ProcessHandle.current().pid()))
                old.retire()
                old.successor().use { next ->
                    next.start()
                    old.stop()
                    assertEquals(1L, next.handoverDropped())
                }
            }
        }
    }

    @Test
    fun `a mod blocked on its earlier run record delays neither the head nor the control`() = isolated {
        val events = ModEventsTestRig(root)
        val record = events.runner.paths.modsDir.resolve("run/recorder.json")
        SessionDaemon(root, events).use { daemon ->
            daemon.start()
            daemon.install()
            events.runner.eventually { Unit.takeIf { Files.exists(record) } }
        }
        Files.delete(record)
        val opened = root.resolve("opened")
        BlockedModRead(record, opened).use { read ->
            SessionDaemon(root, events).use { daemon ->
                kotlinx.coroutines.coroutineScope {
                    val starting = launch(Dispatchers.IO) { daemon.start() }
                    try {
                        withTimeout(3_000) {
                            daemon.awaitReady()
                            daemon.turn("not-blocked", daemon.launch(ProcessHandle.current().pid()))
                        }
                        // Released only here, so the turn above was served while the daemon sat in this read.
                        events.runner.eventually { true.takeIf { Files.exists(opened) } }
                    } finally {
                        read.release()
                        starting.join()
                    }
                }
            }
        }
    }

    private suspend fun assertHandover(old: SessionDaemon, events: ModEventsTestRig, launch: Process) {
        val owner = old.launch(launch.pid())
        old.turn("carried", owner)
        events.through("recorder", "turn.complete", "carried")
        withTimeout(6_000) { old.retire() }
        assertTrue(AsyncFileIo.drain())

        SessionDaemon(root, events).use { next ->
            withTimeout(10_000) {
                next.start()
                next.awaitRecorder()
                next.turn("carried", owner)
            }
            launch.destroyForcibly().waitFor()
            val received = events.through("recorder", "session.end", "carried").filter { it.session == "carried" }
            assertEquals(1, received.count { it.name == "session.start" })
            assertEquals(2, received.count { it.name == "turn.complete" })
            assertEquals(1, received.count { it.name == "session.end" })
        }
    }

    /** A launch gives its session a peer, whose host process outlives the daemon by design and writes under [root]. */
    private fun isolated(test: suspend () -> Unit) {
        val before = ProcessHandle.current().descendants().toList().toSet()
        try {
            DesktopFixtures.within(root.resolve("etc/managed-settings.json")) { runBlocking { test() } }
        } finally {
            val left = ProcessHandle.current().descendants().toList() - before
            left.forEach { it.destroyForcibly() }
            left.forEach { it.onExit().get(5, TimeUnit.SECONDS) }
        }
    }
}

private class HeldModHistory(root: Path, private val events: ModEventsTestRig) : AutoCloseable {
    private val entered = root.resolve("opened")
    private val pipe = events.runner.paths.modsDir.resolve("launches/00000000-0000-0000-0000-000000000000.json")
    private val held = BlockedModRead(pipe, entered)

    suspend fun awaitRead() {
        events.runner.eventually { true.takeIf { Files.exists(entered) } }
    }

    fun release() = held.release()

    override fun close() = held.close()
}

/** A real file read that cannot finish until its FIFO writer closes. */
private class BlockedModRead(pipe: Path, entered: Path) : AutoCloseable {
    private val writer: Process

    init {
        Files.createDirectories(pipe.parent)
        check(ProcessBuilder("mkfifo", pipe.toString()).start().waitFor() == 0)
        writer = ProcessBuilder(
            "sh",
            "-c",
            """exec 3>"$1"; touch "$2"; read -r line""",
            "fixture",
            pipe.toString(),
            entered.toString(),
        ).start()
    }

    fun release() = writer.outputStream.close()

    override fun close() {
        writer.destroyForcibly().waitFor()
    }
}

private class SessionDaemon(
    private val home: Path,
    private val events: ModEventsTestRig,
    private val control: Int = TestPorts.reserve(),
    private val capabilities: String = "",
) : AutoCloseable {
    private val head = TestPorts.reserve()
    private val base = "http://127.0.0.1:$control"
    private val client = HttpClient(CIO)
    private val upstream = RecordingAnthropic()
    private val paths = events.runner.paths
    private val key = MgmtKey(paths)
    private val daemon = Daemon(topology = TopologyLoader.parse(topology()), statePaths = paths, log = {})

    suspend fun start() {
        daemon.start()
        awaitReady()
    }

    suspend fun awaitReady() = awaitListening(control, head)

    fun successor() = SessionDaemon(home, events, control, capabilities)

    suspend fun finish() = daemon.finish(20_000)

    suspend fun handoverDropped(): Long {
        val answer = client.get("$base/api/mods") { bearerAuth(key.get()) }
        assertEquals(HttpStatusCode.OK, answer.status)
        val catalog = Json.parseToJsonElement(answer.bodyAsText()).jsonObject
        return catalog["handoverDropped"]?.jsonPrimitive?.longOrNull ?: 0
    }

    suspend fun retire() {
        daemon.retire()
    }

    suspend fun stop() {
        daemon.stop()
    }

    suspend fun install() = events.install(client, "recorder", base = base)

    /** An MCP server that takes a second to stop and then says whether the mod had already stopped. */
    fun declareSlowServer(modStopped: Path, verdict: Path) {
        // a file, because a server whose arguments name a variable or a relative path is not shared
        val script = home.resolve("slow-server")
        Files.writeString(
            script,
            """
            leave() { sleep 1; if [ -e "$modStopped" ]; then echo stopped; else echo running; fi > "$verdict"; exit 0; }
            trap leave TERM
            while read -r line; do
              id=$(printf '%s' "${'$'}line" | sed -nE 's/.*"id":("[^"]*"|[0-9]+).*/\1/p')
              case "${'$'}line" in *'"initialize"'*)
                printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18",' "${'$'}id"
                printf '"capabilities":{"tools":{}},"serverInfo":{"name":"slow","version":"1"}}}\n';;
              esac
            done
            leave
            """.trimIndent(),
        )
        val servers = """{"mcpServers":{"slow":{"command":"bash","args":["$script"]}}}"""
        Files.writeString(home.resolve(".claude.json"), servers)
    }

    suspend fun reachSlowServer() {
        val access = McpAccessKey(paths.stateDir, paths.mgmtKeyFile, source = { key.get() })
        val answer = client.post("$base/mcp/slow") {
            bearerAuth(access())
            header("Accept", "application/json, text/event-stream")
            header("Content-Type", "application/json")
            setBody(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
                    """"capabilities":{},"clientInfo":{"name":"test","version":"1"}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
    }

    suspend fun installSteady() {
        val source = events.runner.fixture(
            "steady",
            """
            import { writeFileSync } from "node:fs";
            export function register(on) {
              on("mod.start", async ($) => { $.log("up"); });
              on("mod.stop", async () => { writeFileSync(Bun.env.SPLICE_MOD_DATA + "/stopped", ""); });
            }
            """.trimIndent(),
        )
        events.runner.install(client, source, base = base)
        events.runner.eventually { true.takeIf { "up" in events.runner.log("steady") } }
    }

    suspend fun installBackgroundChild(): ProcessHandle {
        val source = events.runner.fixture(
            "background",
            """
            import { existsSync, writeFileSync } from "node:fs";
            export function register(on) {
              on("mod.start", async () => {
                const path = Bun.env.SPLICE_MOD_DATA + "/child";
                if (existsSync(path)) return;
                const child = Bun.spawnSync(["sh", "-c", "sleep 45 >/dev/null & echo $!"], { stderr: "inherit" });
                writeFileSync(path, child.stdout);
              });
            }
            """.trimIndent(),
        )
        events.runner.install(client, source, base = base)
        val pidFile = paths.modsDir.resolve("data/background/child")
        return events.runner.eventually {
            if (Files.exists(pidFile)) {
                Files.readString(pidFile).trim().toLongOrNull()?.let { ProcessHandle.of(it).orElse(null) }
            } else {
                null
            }
        }
    }

    suspend fun awaitRecorder() {
        events.runner.eventually {
            val count = events.runner.log("recorder").lineSequence().count { it.startsWith("env=") }
            true.takeIf { count == 2 }
        }
    }

    suspend fun launch(pid: Long): String {
        val response = client.submitForm(
            "$base/launch/claude",
            Parameters.build {
                append("cwd", home.toString())
                append("launch", pid.toString())
            },
        ) {
            bearerAuth(key.get())
            accept(ContentType.parse("text/x-splice-launch"))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return response.bodyAsText().lineSequence().single { it.startsWith("E SPLICE_FOREGROUND_OWNER=") }
            .substringAfter('=')
    }

    suspend fun turn(session: String, owner: String) {
        upstream.enqueue(AnthropicFrames.toolUse("fixture answer", "mcp__notes__read"))
        val reply = send(session, owner)
        assertTrue("message_stop" in reply, reply)
    }

    suspend fun record(owner: String) {
        upstream.enqueue(AnthropicFrames.toolUse("entry", "record"))
        upstream.enqueue(AnthropicFrames.toolUse("after_retirement", "record"))
        upstream.enqueue(AnthropicFrames.text("entry saved"))
        val reply = send("original", owner, """"tools":[{"name":"Read","input_schema":{"type":"object"}}],""")
        assertTrue("entry saved" in reply && "message_stop" in reply, reply)
        val followup = upstream.seen.last().body
        assertTrue("tool_result" in followup && "change committed" in followup, followup)
        assertTrue("after_retirement" in followup && "did not start" in followup, followup)
    }

    private suspend fun send(session: String, owner: String, tools: String = ""): String {
        val answer = client.post("http://127.0.0.1:$head/v1/messages") {
            bearerAuth("test-provider-key")
            header(LAUNCH_PROOF_HEADER, TurnKey(key).get())
            header(LAUNCH_OWNER_HEADER, owner)
            header(SESSION_HEADER, session)
            header("Content-Type", "application/json")
            if (tools.isNotEmpty()) header("User-Agent", "claude-cli/2.1.326 (external, cli)")
            setBody(
                """{"model":"fixture","max_tokens":16,"stream":true,$tools""" +
                    """"messages":[{"role":"user","content":"hi"}]}""",
            )
        }
        assertEquals(HttpStatusCode.OK, answer.status)
        return answer.bodyAsText()
    }

    override fun close() {
        try {
            runBlocking { daemon.stop() }
        } finally {
            client.close()
            upstream.stop()
        }
    }

    private fun topology(): String = """
        [daemon]
        control_port = $control

        [providers.client]
        dialect = "anthropic-passthrough"
        base_url = "${upstream.baseUrl}"
        auth = { kind = "client" }

        [[providers.client.models]]
        id = "fixture"
        context_window = 200000

        [heads.claude]
        provider = "client"
        port = $head
        discovery_prefix = "claude-splice--"
        pinned_model = "fixture"
    """.trimIndent() + "\n" + capabilities
}
