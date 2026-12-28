// An mcp mode reaching Claude Desktop's own sessions, end to end on a daemon over a fixture home: with Desktop on the
// gateway and the mode on, Desktop's configuration names the mode's server through splice's stdio bridge, and a session
// that starts the bridge lists the mode's tools with their `_meta` as the mode's folder writes it, calls one and reads
// its page. Switched on and off through `PUT /api/modes` while the daemon runs, the configuration follows without a
// restart, for Desktop to read at its next start.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.app.control.engine.ControlRouteClaims
import splice.client.desktop.DesktopAppConfig
import splice.client.mcp.McpAccessKey
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.json.SpliceJson
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.lifecycle.seatd.RuntimeFixture
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessSyncSeams
import splice.modeshost.ModeBoot
import splice.mods.testing.ModVerbs
import splice.setup.testing.StdioBridge
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** An Anthropic Messages provider whose `/v1/models` lists one model, so the door has something to serve. */
private class ModeDesktopProvider {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val listing = """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}]}""".toByteArray()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            val _ = ex.requestBody.readBytes()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, listing.size.toLong())
            ex.responseBody.use { it.write(listing) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

private const val FEEDS_MODE = "[modes.visual]\non = true\nserver_routes = true"
private const val FEED_PATH = "/api/visual/feeds/wire"

/** The fixture's folders and the daemon's key, as a check reads them. */
private data class ModeDesktopFixture(
    val tmp: Path,
    val env: EnvReader,
    val statePaths: StatePaths,
    val mgmt: String,
    val handover: suspend () -> Unit,
) {
    val home: Path get() = tmp.resolve("home")

    /** Desktop's isolated Claude (Splice) gateway profile, where its `claude_desktop_config.json` is written. */
    val profile: Path
        get() = checkNotNull(DesktopAppConfig(env).library.parent?.parent).resolve("claude-splice/Claude-3p")
}

class DesktopMcpModeDaemonTest {
    private val client = HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 30_000 } }
    private val json = SpliceJson.ignoreUnknown
    private val controlPort = TestPorts.reserve()

    @Test
    fun `Desktop on the gateway lists a mode that is on, and its session lists, calls and reads it through the bridge`(
        @TempDir tmp: Path,
    ) {
        daemon(tmp, "[modes.visual]\non = true") { fixture ->
            post(fixture.mgmt, "/api/desktop/on")
            val bridge = fixture.statePaths.stateDir.resolve("desktop-mcp").toAbsolutePath().toString()
            val entry = servers(fixture).getValue("visual").jsonObject
            assertEquals(bridge, entry.getValue("command").jsonPrimitive.content)
            assertEquals(listOf("visual"), entry.getValue("args").jsonArray.map { it.jsonPrimitive.content })
            val written = Files.readString(fixture.profile.resolve(DESKTOP_CONFIG))
            assertFalse(
                "Bearer" in written || "headers" in written || "127.0.0.1:$controlPort" in written,
                "Desktop's file names no key, header or address: $written",
            )

            val answers = session(
                fixture,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
                    """"capabilities":{},"clientInfo":{"name":"desktop-fixture","version":"1"}}}""",
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"read_me","arguments":{}}}""",
                """{"jsonrpc":"2.0","id":4,"method":"resources/read","params":{"uri":"ui://visual/reply.html"}}""",
            )
            assertEquals("visual", answers.getValue(1).getValue("serverInfo").jsonObject.str("name"))
            val tools = answers.getValue(2).getValue("tools").jsonArray.map { it.jsonObject }
            assertEquals(listOf("read_me", "show_widget", "html_render", "feed"), tools.map { it.str("name") })
            val meta = """{"ui":{"resourceUri":"ui://visual/reply.html","visibility":["model"]}}"""
            assertEquals(meta, tools.single { it.str("name") == "show_widget" }.getValue("_meta").toString())
            assertEquals(meta, tools.single { it.str("name") == "html_render" }.getValue("_meta").toString())
            assertEquals("false", answers.getValue(3).getValue("isError").toString())
            val page = answers.getValue(4).getValue("contents").jsonArray.single().jsonObject
            assertEquals("text/html;profile=mcp-app", page.str("mimeType"))
            assertEquals(resource("splice-modes/visual/resources/reply.html"), page.str("text"))
        }
    }

    // Dec 21, 2026: Desktop runs the program twice for each server, and each was a Java process of about 180 MB.
    @Test
    fun `the program Desktop runs for a mode's server answers it without Java, and leaves any other to the bridge`(
        @TempDir tmp: Path,
    ) {
        assumeTrue(perl("-MJSON::PP", "-MTime::HiRes", "-e", "1").start().waitFor() == 0, "this machine has no Perl")
        daemon(tmp, "[modes.visual]\non = true") { fixture ->
            post(fixture.mgmt, "/api/desktop/on")
            val state = fixture.statePaths.stateDir
            val process = ProcessBuilder(state.resolve("desktop-mcp").toString(), "visual").start()
            try {
                val asked = process.outputStream.bufferedWriter()
                val answers = process.inputStream.bufferedReader()
                val ask = { line: String ->
                    asked.write(line + "\n")
                    asked.flush()
                }
                ask("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
                val opened = answers.readLine().orEmpty()
                assertTrue("\"visual\"" in opened, opened)
                val program = process.info().command().orElse("")
                assertTrue("perl" in program, "what Desktop's process runs now: $program")
                ask("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
                ask("""{"jsonrpc":"2.0","id":"tools","method":"tools/list"}""")
                val tools = json.parseToJsonElement(answers.readLine()).jsonObject
                assertEquals("tools", tools.str("id"))
                assertTrue("show_widget" in tools.getValue("result").toString())
                ask("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"no_such"}}""")
                assertTrue("Unknown tool" in answers.readLine())
                ask("not json")
                assertTrue("-32700" in answers.readLine())
                asked.close()
                assertEquals(0, process.waitFor(), "it ends with Desktop's side")
            } finally {
                process.destroyForcibly()
            }
            val key = state.resolve("mcp-hub/access-key").toString()
            val relay = state.resolve("desktop-mcp-relay").toString()
            val other = perl(relay, "$controlPort", key, "elsewhere", "/bin/echo", "the bridge").start()
            assertEquals("the bridge", other.inputStream.bufferedReader().readText().trim())
        }
    }

    private fun perl(vararg words: String): ProcessBuilder = ProcessBuilder(listOf("/usr/bin/env", "perl") + words)

    @Test
    fun `HTTP and stdio refuse malformed feed JSON without replacing the feed`(@TempDir tmp: Path) {
        daemon(tmp, FEEDS_MODE) { fixture ->
            post(fixture.mgmt, "/api/desktop/on")
            assertEquals(200, feedPut(fixture, "7"))
            val malformed = feedCall("\"raw\ttab\"")
            val latin1 = feedCall("\"café\"").toByteArray(Charsets.ISO_8859_1)
            assertEquals(400, feedRpc(fixture, malformed.encodeToByteArray()).first)
            assertEquals(400, feedRpc(fixture, latin1).first)
            feedAlias(fixture)

            for (server in listOf("visual", "cards")) {
                assertEquals(200, feedPut(fixture, "7"))
                malformedStdio(fixture, server, malformed, latin1)
                assertEquals("7", get(fixture.mgmt, FEED_PATH).getValue("data").toString(), server)

                val value = """{"rows":[[1,2],{"label":"ready"}],"number":-0.2500e+02}"""
                val answer = feedStdio(fixture, server, feedCall(value))
                assertEquals("false", answer.getValue("result").jsonObject.getValue("isError").toString(), server)
                assertEquals(value, get(fixture.mgmt, FEED_PATH).getValue("data").toString(), server)
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `feed PUT and MCP agree on deep values and on Unicode in keys and values`(@TempDir tmp: Path) {
        daemon(tmp, FEEDS_MODE) { fixture ->
            post(fixture.mgmt, "/api/desktop/on")
            assertEquals(200, feedPut(fixture, "7"))
            val invalid = listOf(""""\uD800"""", """{"\uD800":1,"?":2}""", """{"nested":["\uDC00"]}""")
            for (value in invalid) {
                assertEquals(400, feedPut(fixture, value), value)
                val (status, reply) = feedRpc(fixture, feedCall(value).encodeToByteArray())
                val refused = when (status) {
                    400 -> reply["error"]?.jsonObject?.get("code").toString() == "-32600"
                    200 -> reply["result"]?.jsonObject?.get("isError").toString() == "true"
                    else -> false
                }
                assertTrue(refused, "$value: HTTP $status: $reply")
                assertEquals("7", get(fixture.mgmt, FEED_PATH).getValue("data").toString())
            }

            val unicode = """{"😃":"🚀","?":2}"""
            assertEquals(200, feedPut(fixture, unicode))
            val data = get(fixture.mgmt, FEED_PATH).getValue("data").jsonObject
            assertEquals("🚀", data.getValue("😃").jsonPrimitive.content)
            assertEquals("2", data.getValue("?").toString())

            for (depth in listOf(510, 520)) {
                val deep = "[".repeat(depth) + "0" + "]".repeat(depth)
                assertEquals(200, feedPut(fixture, deep), "PUT depth $depth")
                val (_, result) = feedRpc(fixture, feedCall(deep).encodeToByteArray())
                val isError = result.getValue("result").jsonObject.getValue("isError")
                assertEquals("false", isError.toString(), "MCP depth $depth")
                var read = get(fixture.mgmt, FEED_PATH).getValue("data")
                repeat(depth) { read = read.jsonArray.single() }
                assertEquals("0", read.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `an open Desktop project bridge survives daemon handover without another launch`(@TempDir tmp: Path) {
        daemon(tmp, "") { fixture ->
            val project = Files.createDirectory(tmp.resolve("work")).toRealPath()
            val mod = Files.createDirectories(project.resolve(".splice/mods/harbor"))
            Files.setPosixFilePermissions(fixture.home, PosixFilePermissions.fromString("rwx------"))
            val trust = fixture.home.resolve(".claude.json")
            fun grant(value: Boolean) {
                Files.writeString(trust, """{"projects":{"$project":{"hasTrustDialogAccepted":$value}}}""")
            }
            grant(true)
            Files.setPosixFilePermissions(trust, PosixFilePermissions.fromString("rw-------"))
            Files.writeString(
                Files.createDirectory(mod.resolve(".splice-mod")).resolve("mod.json"),
                """{"name":"harbor","version":"1.0.0","description":"Harbor","tools":["dock"]}""",
            )
            val tools = Files.createDirectory(mod.resolve("tools"))
            Files.writeString(tools.resolve("dock.json"), """{"type":"object"}""")
            Files.writeString(tools.resolve("dock.md"), "Dock a boat")
            val hooks = Files.createDirectory(mod.resolve("hooks"))
            Files.writeString(hooks.resolve("hooks.json"), """{"modules":["./register.ts"]}""")
            Files.writeString(
                hooks.resolve("register.ts"),
                """
                export function register(on) {
                  on("tool.call", { server: "harbor", tool: "dock" }, async () =>
                    ({ content: [{ type: "text", text: "docked" }] }));
                }
                """.trimIndent(),
            )
            post(fixture.mgmt, "/api/desktop/on")
            launch(fixture, project)
            awaitHarbor(fixture, present = true)

            ProjectBridge(fixture).use { bridge ->
                bridge.initialize()
                bridge.dock()
                fixture.handover()
                bridge.dock()
                assertTrue("harbor" in servers(fixture))
                ProjectBridge(fixture).use { it.initialize() }
                grant(false)
                bridge.refused()
                grant(true)
                bridge.docksAgain()
                Files.move(mod, tmp.resolve("removed"))
                awaitHarbor(fixture, present = false)
                bridge.refused()
            }
        }
    }

    private fun awaitHarbor(fixture: ModeDesktopFixture, present: Boolean) {
        fixture.profile.fileSystem.newWatchService().use { changes ->
            fixture.profile.register(changes, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (("harbor" in servers(fixture)) != present) {
                val key = checkNotNull(changes.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    "Desktop did not publish harbor presence=$present"
                }
                key.pollEvents()
                check(key.reset())
            }
        }
    }

    private suspend fun malformedStdio(
        fixture: ModeDesktopFixture,
        server: String,
        malformed: String,
        latin1: ByteArray,
    ) {
        val refusal = feedStdio(fixture, server, malformed)
        assertEquals("92", refusal.getValue("id").jsonPrimitive.content)
        assertTrue("error" in refusal, "$server: $refusal")

        val errors = mutableListOf<String>()
        val err = TerminalOutput { errors += it }
        assertEquals(1, bridge(fixture).run(server, latin1.inputStream(), ByteArrayOutputStream(), err))
        assertTrue(errors.any { "UTF-8" in it }, "$server: $errors")
    }

    private suspend fun feedStdio(fixture: ModeDesktopFixture, server: String, request: String): JsonObject {
        val stdout = ByteArrayOutputStream()
        val errors = mutableListOf<String>()
        val asked = (request + "\n").byteInputStream()
        val ran = bridge(fixture).run(server, asked, stdout, TerminalOutput { errors += it })
        assertEquals(0, ran, "$server: $errors")
        return json.parseToJsonElement(stdout.toString(Charsets.UTF_8).trim()).jsonObject
    }

    private fun feedAlias(fixture: ModeDesktopFixture) {
        val bearer = JsonPrimitive("Bearer ${feedBearer(fixture)}")
        Files.writeString(
            fixture.home.resolve(".claude.json"),
            """{"mcpServers":{"cards":{"type":"http","url":"http://127.0.0.1:$controlPort/mcp/visual","headers":""" +
                """{"Authorization":$bearer}}}}""",
        )
    }

    private fun feedBearer(fixture: ModeDesktopFixture): String =
        McpAccessKey(stateDir = fixture.statePaths.stateDir, source = { fixture.mgmt })()

    private fun feedCall(value: String): String =
        """{"jsonrpc":"2.0","id":92,"method":"tools/call","params":""" +
            """{"name":"feed","arguments":{"name":"wire","data":$value}}}"""

    private suspend fun feedPut(fixture: ModeDesktopFixture, value: String): Int =
        client.put("http://127.0.0.1:$controlPort$FEED_PATH") {
            header("Authorization", "Bearer ${fixture.mgmt}")
            header("Content-Type", "application/json")
            setBody(value)
        }.status.value

    private suspend fun feedRpc(fixture: ModeDesktopFixture, bytes: ByteArray): Pair<Int, JsonObject> {
        val key = feedBearer(fixture)
        val reply = client.post("http://127.0.0.1:$controlPort/mcp/visual") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("Accept", "application/json")
            setBody(bytes)
        }
        return reply.status.value to json.parseToJsonElement(reply.bodyAsText()).jsonObject
    }

    // Before 0.7.0's on_for, visual shipped off for every caller, and this test began with Desktop listing no visual.
    @Test
    fun `visual is Desktop's with nothing in splice toml, and on false, true and cleared are followed while it runs`(
        @TempDir tmp: Path,
    ) {
        daemon(tmp, "") { fixture ->
            post(fixture.mgmt, "/api/desktop/on")
            assertEquals(listOf("visual"), servers(fixture).keys.toList(), "on for Claude Desktop by its manifest")
            val freshFile = Files.readString(fixture.profile.resolve(DESKTOP_CONFIG))
            assertEquals(emptyList<String>(), ownServers(fixture, launch(fixture)), "and not for claude on the door")
            val row = get(fixture.mgmt, "/api/modes").getValue("modes").jsonArray.map { it.jsonObject }
                .single { it.str("name") == "visual" }
            assertEquals("""{"value":false,"from":"manifest"}""", row.getValue("on").toString())
            val callers = row.getValue("callers").jsonObject
            assertEquals("""{"on":true,"from":"manifest"}""", callers.getValue("desktop").toString())
            assertEquals("""{"on":false,"from":"manifest"}""", callers.getValue("door").toString())
            switch(fixture.mgmt, """{"on":false}""")
            assertFalse("visual" in servers(fixture), "off for every session, Desktop included")
            val said = refusal(fixture)
            assertTrue("no MCP server named 'visual' is active" in said, "a Desktop holding the entry is told: $said")
            switch(fixture.mgmt, """{"on":true}""")
            assertEquals(listOf("visual"), servers(fixture).keys.toList())
            assertEquals(listOf("visual"), ownServers(fixture, launch(fixture)), "on for every session, the door's too")
            switch(fixture.mgmt, """{"on":null}""")
            assertEquals(freshFile, Files.readString(fixture.profile.resolve(DESKTOP_CONFIG)), "back to the default")
            assertEquals(emptyList<String>(), ownServers(fixture, launch(fixture)), "and the door has it no more")
            val back = get(fixture.mgmt, "/api/modes").getValue("modes").jsonArray.map { it.jsonObject }
                .single { it.str("name") == "visual" }.getValue("callers").jsonObject
            assertEquals("""{"on":true,"from":"manifest"}""", back.getValue("desktop").toString())
            assertEquals("""{"on":false,"from":"manifest"}""", back.getValue("door").toString())
        }
    }

    @Test
    fun `with its own state folder, the person's server in Desktop's file keeps the name at launch and in the list`(
        @TempDir tmp: Path,
    ) {
        daemon(tmp, "[modes.visual]\non = true", state = tmp.resolve("srv/splice/state"), xdg = false) { fixture ->
            assertEquals(listOf("visual"), ownServers(fixture, launch(fixture)), "the mode, before the person has one")
            val theirs = Files.createDirectories(fixture.profile).resolve(DESKTOP_CONFIG)
            Files.writeString(theirs, """{"mcpServers":{"visual":{"command":"/opt/visual/bin/serve"}}}""")
            val row = get(fixture.mgmt, "/api/modes").getValue("modes").jsonArray.map { it.jsonObject }
                .single { it.str("name") == "visual" }
            assertEquals("true", row.getValue("server_taken").toString(), "GET /api/modes says the name is theirs")
            assertEquals(emptyList<String>(), ownServers(fixture, launch(fixture)), "and no launch is given the mode")
        }
    }

    /** A daemon over a splice.toml with one provider, no heads and [modes], carrying the modes its jar carries, with
     *  the daemon's state at [state] and Desktop's configuration under [tmp]: in `XDG_CONFIG_HOME` where [xdg], else
     *  where Desktop keeps it in the home folder. */
    private fun daemon(
        tmp: Path,
        modes: String,
        state: Path = tmp.resolve("state"),
        xdg: Boolean = true,
        check: suspend (ModeDesktopFixture) -> Unit,
    ) {
        val provider = ModeDesktopProvider()
        val home = Files.createDirectories(tmp.resolve("home"))
        RuntimeFixture.install(home)
        val config = tmp.resolve("splice.toml").also { Files.writeString(it, toml(tmp, provider.baseUrl, modes)) }
        val fixture = mapOf(
            "HOME" to home.toString(),
            "SPLICE_BUN" to ModVerbs().bun()?.toString(),
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString().takeIf { xdg },
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONFIG" to config.toString(),
            "SPLICE_CONTROL_PORT" to controlPort.toString(),
        )
        val env = EnvReader { fixture[it] }
        Files.createDirectories(DesktopAppConfig(env).library)
        try {
            UserHome.within(home) {
                DesktopFixtures.within(tmp.resolve("etc/managed-settings.json")) {
                    runBlocking {
                        val statePaths = StatePaths(baseOverride = state, envReader = env)
                        val mgmt = MgmtKey(statePaths).get()
                        fun boot() = Daemon(
                            topology = TopologyLoader.loadOrMaterialize(config),
                            statePaths = statePaths,
                            log = {},
                            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                            topologyPath = config,
                            startup = DaemonStartup(
                                modeBoot = ModeBoot(Thread.currentThread().contextClassLoader, ::ControlRouteClaims),
                            ),
                        )
                        var daemon = boot()
                        daemon.start()
                        try {
                            awaitListening(controlPort)
                            check(
                                ModeDesktopFixture(tmp, env, statePaths, mgmt) {
                                    val old = daemon
                                    old.retire()
                                    try {
                                        daemon = boot()
                                        daemon.start()
                                        awaitListening(controlPort)
                                        old.finish(5_000)
                                    } finally {
                                        old.stop()
                                    }
                                },
                            )
                        } finally {
                            daemon.stop()
                        }
                    }
                }
            }
        } finally {
            provider.stop()
            client.close()
        }
    }

    /** The servers Desktop's gateway profile lists; none when splice has written it none. */
    private fun servers(fixture: ModeDesktopFixture): JsonObject {
        val file = fixture.profile.resolve(DESKTOP_CONFIG)
        if (!Files.exists(file)) return JsonObject(emptyMap())
        val config = json.parseToJsonElement(Files.readString(file)).jsonObject
        return config["mcpServers"]?.jsonObject ?: JsonObject(emptyMap())
    }

    /** What a session's [lines] are answered, by request id, through the bridge Desktop starts for `visual`. */
    private suspend fun session(fixture: ModeDesktopFixture, vararg lines: String): Map<Int, JsonObject> {
        val out = ByteArrayOutputStream()
        val err = mutableListOf<String>()
        val input = ByteArrayInputStream(lines.joinToString("\n", postfix = "\n").toByteArray())
        val ran = bridge(fixture).run("visual", input, out, TerminalOutput { err += it })
        assertEquals(0, ran, err.toString())
        return out.toString(Charsets.UTF_8).lines().filter(String::isNotBlank).map { json.parseToJsonElement(it) }
            .associate { reply ->
                val answer = reply.jsonObject
                answer.getValue("id").jsonPrimitive.content.toInt() to
                    checkNotNull(answer["result"]?.jsonObject) { "an error came back: $answer" }
            }
    }

    /** What the bridge says on stderr when it can't reach `visual`. */
    private suspend fun refusal(fixture: ModeDesktopFixture): String {
        val err = mutableListOf<String>()
        val nothing = ByteArrayInputStream(ByteArray(0))
        val ran = bridge(fixture).run("visual", nothing, ByteArrayOutputStream(), TerminalOutput { err += it })
        assertEquals(1, ran)
        return err.joinToString("\n")
    }

    private fun bridge(fixture: ModeDesktopFixture) = StdioBridge(
        env = fixture.env,
        home = fixture.home,
        seams = McpHarnessSyncSeams(frontLive = McpFrontCheck { _, _ -> false }, controlPortOverride = controlPort),
    )

    private suspend fun get(mgmt: String, path: String): JsonObject {
        val response = client.get("http://127.0.0.1:$controlPort$path") { header("Authorization", "Bearer $mgmt") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject
    }

    /** The argv a launch of `claude` on the door answers, asked as the shim asks. */
    private suspend fun launch(fixture: ModeDesktopFixture, cwd: Path = fixture.home): List<String> {
        val response = client.post("http://127.0.0.1:$controlPort/launch/claude") {
            header("Authorization", "Bearer ${fixture.mgmt}")
            header("Content-Type", "application/json")
            setBody("""{"cwd":${JsonPrimitive(cwd.toString())}}""")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject.getValue("argv").jsonArray.map { it.jsonPrimitive.content }
    }

    /** The servers [argv]'s files in splice's state folder name, as `--mcp-config <file>` or `--mcp-config=<file>`. */
    private fun ownServers(fixture: ModeDesktopFixture, argv: List<String>): List<String> {
        val given = argv.indices.mapNotNull { at ->
            when {
                argv[at] == "--mcp-config" -> argv.getOrNull(at + 1)
                argv[at].startsWith("--mcp-config=") -> argv[at].removePrefix("--mcp-config=")
                else -> null
            }
        }
        val state = fixture.statePaths.stateDir.toString()
        return given.filter { it.startsWith(state) }.flatMap { file ->
            json.parseToJsonElement(Files.readString(Path.of(file))).jsonObject.getValue("mcpServers").jsonObject.keys
        }
    }

    private suspend fun post(mgmt: String, path: String) {
        val body = "{}"
        val response = client.post("http://127.0.0.1:$controlPort$path") {
            header("Authorization", "Bearer $mgmt")
            setBody(body)
        }
        assertEquals(200, response.status.value, response.bodyAsText())
    }

    private suspend fun switch(mgmt: String, body: String) {
        val response = client.put("http://127.0.0.1:$controlPort/api/modes/visual") {
            header("Authorization", "Bearer $mgmt")
            header("Content-Type", "application/json")
            setBody(body)
        }
        assertEquals(200, response.status.value, response.bodyAsText())
    }

    private fun resource(name: String): String =
        checkNotNull(Thread.currentThread().contextClassLoader.getResourceAsStream(name)) { name }
            .use { it.readBytes().toString(Charsets.UTF_8) }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun toml(tmp: Path, base: String, modes: String): String {
        val key = tmp.resolve("anthropic.json").also { Files.writeString(it, """{"api_key":"sk-fixture"}""") }
        return """
            |[daemon]
            |control_port = $controlPort
            |
            |[providers.anthropic]
            |dialect = "anthropic-passthrough"
            |base_url = "$base"
            |auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
            |pinned_model = "claude-opus-5-5"
            |[[providers.anthropic.models]]
            |id = "claude-opus-5-5"
            |context_window = 200000
            |
            |$modes
        """.trimMargin()
    }
}

/** The actual CLI subprocess, kept open exactly as Desktop keeps it across the daemon swap. */
private class ProjectBridge(fixture: ModeDesktopFixture) : AutoCloseable {
    private val process = ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin/java").toString(),
        "-Duser.home=${fixture.home}",
        "-cp",
        System.getProperty("java.class.path"),
        "splice.app.MainKt",
        "mcp",
        "stdio",
        "harbor",
    ).apply {
        directory(fixture.home.toFile())
        environment().clear()
        for (key in listOf("HOME", "XDG_CONFIG_HOME", "SPLICE_CONFIG", "SPLICE_CONTROL_PORT", "SPLICE_STATE_DIR")) {
            environment()[key] = checkNotNull(fixture.env(key))
        }
        redirectError(ProcessBuilder.Redirect.INHERIT)
    }.start()
    private val input = process.outputStream.bufferedWriter()
    private val output = process.inputStream.bufferedReader()
    private val reading = Executors.newSingleThreadExecutor()
    private var id = 0

    fun initialize() {
        val result = ask("initialize", """{"protocolVersion":"2025-06-18","capabilities":{}}""")
        assertTrue("result" in result, result.toString())
        input.write("""{"jsonrpc":"2.0","method":"notifications/initialized"}""" + "\n")
        val list = ask("tools/list", "{}")
        val tools = list["result"]?.jsonObject?.get("tools")?.jsonArray
        assertEquals("dock", tools?.single()?.jsonObject?.get("name")?.jsonPrimitive?.content, list.toString())
    }

    fun dock() {
        val answer = ask("tools/call", """{"name":"dock","arguments":{}}""")
        val content = answer["result"]?.jsonObject?.get("content")?.jsonArray
        assertEquals("docked", content?.single()?.jsonObject?.get("text")?.jsonPrimitive?.content, answer.toString())
    }

    /** A folder scan while trust was away stopped the mod, so once trusted again it is loading for a moment. */
    fun docksAgain() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while ("error" in ask("tools/list", "{}")) {
            check(System.nanoTime() < deadline) { "the mod did not come back after its project was trusted again" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50))
        }
        dock()
    }

    fun refused() {
        val answer = ask("tools/list", "{}")
        assertTrue("error" in answer, answer.toString())
    }

    private fun ask(method: String, params: String): JsonObject {
        input.write("""{"jsonrpc":"2.0","id":${++id},"method":"$method","params":$params}""" + "\n")
        input.flush()
        val line = reading.submit<String?> { output.readLine() }.get(30, TimeUnit.SECONDS)
        val answer = Json.parseToJsonElement(checkNotNull(line) { "bridge exited" }).jsonObject
        assertEquals(id.toString(), answer["id"].toString())
        return answer
    }

    override fun close() {
        try {
            input.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        } finally {
            reading.shutdownNow()
            output.close()
        }
    }
}

private const val DESKTOP_CONFIG = "claude_desktop_config.json"
