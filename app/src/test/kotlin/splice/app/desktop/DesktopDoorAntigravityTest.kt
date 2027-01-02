package splice.app.desktop

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.AntigravityJoin
import splice.app.provider.ServingProviders
import splice.client.desktop.DesktopAppConfig
import splice.core.capability.ToolLimits
import splice.core.client.AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.json.SpliceJson
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAct
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.DesktopRuntime
import splice.desktop.setup.DesktopSettingsFile
import splice.desktop.setup.DesktopSettingsTidy
import splice.desktop.setup.DesktopSwitch
import splice.desktop.testing.DesktopFixtures
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds
import splice.upstream.Waiter
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.util.concurrent.TimeUnit

class DesktopDoorAntigravityTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `closing the connection during a quiet reply cancels the ACP prompt`() =
        UserHome.within(tempDir.resolve("disconnect")) {
            runBlocking {
                buildHarness().use { harness ->
                    harness.providers.publish()
                    val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                        routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    }
                    server.start(wait = false)
                    try {
                        val port = server.engine.resolvedConnectors().single().port
                        disconnectAfterText(port, harness.desktopKey.get())
                    } finally {
                        server.stop(0, 0)
                    }
                }
            }
        }

    private fun disconnectAfterText(port: Int, key: String) {
        val signals = Files.createDirectory(tempDir.resolve("signals"))
        val body = """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
            """"messages":[{"role":"user","content":"hold-open"}]}"""
        signals.fileSystem.newWatchService().use { events ->
            signals.register(events, ENTRY_CREATE)
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 15_000
                val request = "POST /door/v1/messages HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    "Authorization: Bearer $key\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${body.length}\r\n\r\n$body"
                socket.getOutputStream().write(request.toByteArray())
                val lines = socket.getInputStream().bufferedReader().lineSequence()
                assertTrue(lines.any { "Hello from Gemini 4 Neon" in it })
            }
            assertTrue(events.poll(10, TimeUnit.SECONDS) != null, "agent did not receive session/cancel")
            assertTrue(Files.exists(signals.resolve("cancelled")))
        }
    }

    @Test
    fun `a call that names its weights never reaches agy, and the same call without them does`() =
        UserHome.within(tempDir.resolve("named-weights")) {
            testApplication {
                val prompts = Files.createFile(tempDir.resolve("large-prompts"))
                buildHarness().use { harness ->
                    harness.providers.publish()
                    routing {
                        post("/door/v1/messages") { harness.door.messages(call) }
                        post("/door/v1/messages/count_tokens") { harness.door.countTokens(call) }
                    }
                    suspend fun ask(path: String, pin: String?) = client.post("/door/v1/messages$path") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        pin?.let { header("X-Torad-Requested-Model-SHA256", it) }
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                """"messages":[{"role":"user","content":"hi"}]}""",
                        )
                    }
                    for (path in listOf("", "/count_tokens")) {
                        val refused = ask(path, "a".repeat(64))
                        val said = refused.bodyAsText()
                        assertEquals(HttpStatusCode.BadRequest, refused.status, said)
                        assertTrue("which weights" in said && "Gemini 4 Neon" !in said, said)
                    }
                    assertEquals("", Files.readString(prompts), "agy was asked nothing")
                    assertTrue("Hello from Gemini 4 Neon" in ask("", pin = null).bodyAsText())
                    assertTrue("session/prompt" in Files.readString(prompts))
                }
            }
        }

    @Test
    fun `Chat and project host loops reach ACP but native Code and terminal callers do not`() =
        UserHome.within(tempDir.resolve("home")) {
            testApplication {
                val harness = buildHarness(delayedInstall = true)
                harness.providers.publish()
                routing {
                    post("/door/v1/messages") { harness.door.messages(call) }
                    post("/door/v1/messages/count_tokens") { harness.door.countTokens(call) }
                }
                val chatBody =
                    """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,""" +
                        """"stream":true,"messages":[{"role":"user","content":"hi"}]}"""
                try {
                    val chatRes = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(HttpHeaders.UserAgent, "Anthropic/JS 0.39.0")
                        contentType(ContentType.Application.Json)
                        setBody(chatBody)
                    }
                    assertEquals(HttpStatusCode.OK, chatRes.status)
                    val sse = chatRes.bodyAsText()
                    assertTrue(sse.contains("Hello from Gemini 4 Neon"), sse)
                    assertTrue(sse.contains("event: message_start") && sse.contains("event: message_stop"), sse)

                    val countRes = client.post("/door/v1/messages/count_tokens") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        contentType(ContentType.Application.Json)
                        setBody(chatBody)
                    }
                    assertEquals(HttpStatusCode.OK, countRes.status)
                    assertTrue(countRes.bodyAsText().contains("input_tokens"))

                    val tools = listOf("Bash", "Read", "Edit").joinToString(",") {
                        """{"name":"$it","input_schema":{"type":"object"}}"""
                    }
                    val hostBody = """{"tools":[$tools],${chatBody.drop(1)}"""
                    suspend fun hostPost(
                        path: String,
                        key: String,
                        entry: String = "cli",
                    ) = client.post("/door/v1/messages$path") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        header(HttpHeaders.UserAgent, "claude-cli/2.1.358 (external, $entry)")
                        header("x-app", "cli")
                        header(SESSION_HEADER, "desktop-project")
                        contentType(ContentType.Application.Json)
                        setBody(hostBody)
                    }

                    val key = harness.desktopKey.get()
                    for (path in listOf("", "/count_tokens")) {
                        val code = hostPost(path, key, "claude-desktop-3p, sdk-cli")
                        assertEquals(HttpStatusCode.BadRequest, code.status)
                        val reason = code.bodyAsText()
                        assertTrue("seatd-pipe" in reason && "splice doctor" in reason, reason)
                        assertEquals(HttpStatusCode.OK, hostPost(path, key, "local-agent, sdk-cli").status)
                    }
                    val counted = hostPost("/count_tokens", key)
                    assertEquals(HttpStatusCode.OK, counted.status)
                    assertTrue("input_tokens" in counted.bodyAsText())
                    val reply = hostPost("", key)
                    assertEquals(HttpStatusCode.OK, reply.status)
                    val events = reply.bodyAsText()
                    assertTrue("Hello from Gemini 4 Neon" in events && "event: message_stop" in events, events)
                    assertEquals(HttpStatusCode.BadRequest, hostPost("/count_tokens", harness.termToken).status)

                    val termRes = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.termToken}")
                        contentType(ContentType.Application.Json)
                        setBody(chatBody)
                    }
                    assertEquals(HttpStatusCode.BadRequest, termRes.status)
                    assertTrue(termRes.bodyAsText().contains("no model is in the door"))
                } finally {
                    harness.close()
                }
            }
        }

    @Test
    fun `Desktop estimates the same active context before and after replaying an archive`() =
        UserHome.within(tempDir.resolve("switch-count")) {
            testApplication {
                buildHarness().use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages/count_tokens") { harness.door.countTokens(call) } }
                    suspend fun count(archive: String, tail: String): Long {
                        val result = client.post("/door/v1/messages/count_tokens") {
                            header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"model":"claude-antigravity--gem-4-neon","messages":[$archive""" +
                                    """{"role":"user","isCompactSummary":true,"content":"current notes"},""" +
                                    """{"role":"assistant","content":"checked"},{"role":"user","content":"$tail"}]}""",
                            )
                        }
                        assertEquals(HttpStatusCode.OK, result.status)
                        val response = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, result.bodyAsText())
                        return requireNotNull(JsonScalars.long(response, "input_tokens"))
                    }
                    val archive = "archive".repeat(150_000)
                    val old = """{"role":"user","content":"$archive"},{"role":"assistant","content":"ok"},"""
                    val short = count("", "new turn")
                    assertTrue(short > 0)
                    assertEquals(short, count(old, "new turn"))
                    assertTrue(count(old, "more".repeat(400)) > short)
                }
            }
        }

    @Test
    fun `switching a gateway chat sends only the latest summary and following turns to agy`() =
        UserHome.within(tempDir.resolve("switch")) {
            testApplication {
                buildHarness().use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    val log = Files.createFile(tempDir.resolve("large-prompts"))
                    val summary = "This session is being continued from a previous conversation " +
                        "that ran out of context."
                    val archived = "archive".repeat(150_000)
                    val response = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """
                            {"model":"claude-antigravity--gem-4-neon","stream":false,"max_tokens":128,"messages":[
                              {"role":"user","content":"$summary obsolete"},
                              {"role":"assistant","content":"$archived"},
                              {"role":"user","content":[{"type":"text","text":"<system-reminder>auto</system-reminder>"},
                                {"type":"text","text":"$summary active summary"}]},
                              {"role":"assistant","content":"$summary quoted"},
                              {"role":"user","content":[{"type":"text","text":"Compare this transcript"},
                                {"type":"text","text":"$summary user quote"}]},
                              {"role":"assistant","content":"acknowledged"},
                              {"role":"user","content":[{"type":"tool_result","tool_use_id":"a","content":"value"},
                                {"type":"text","text":"$summary mixed callback"}]},
                              {"role":"assistant","content":"noted"},
                              {"role":"user","content":"Keep the tail"}
                            ]}
                            """.trimIndent(),
                        )
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertTrue("Gemini received the tail" in response.bodyAsText())
                    val text = Files.readAllLines(log).single()
                    assertTrue("obsolete" !in text && "archive" !in text)
                    assertTrue("active summary" in text && "quoted" in text)
                    assertTrue("user quote" in text && "mixed callback" in text)
                    assertEquals(1, Regex("Keep the tail").findAll(text).count())
                }
            }
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `oversize Gemini messages and replays reach the same process in full before the client sees a reply`() =
        UserHome.within(tempDir.resolve("compact")) {
            testApplication {
                buildHarness().use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    val question = "Keep the tail"
                    val marker = "Your task is to create a detailed summary of this conversation"
                    val history = "界".repeat(65_000)
                    suspend fun ask(prior: String?, latest: String, stream: Boolean) =
                        client.post("/door/v1/messages") {
                            header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                            contentType(ContentType.Application.Json)
                            val turns = prior?.let {
                                """{"role":"user","content":"start"},{"role":"assistant","content":"$it"},"""
                            }.orEmpty()
                            setBody(
                                """{"model":"claude-antigravity--gem-4-neon","stream":$stream,"max_tokens":128,""" +
                                    """"messages":[$turns{"role":"user","content":"$latest"}]}""",
                            )
                        }
                    val log = Files.createFile(tempDir.resolve("large-prompts"))
                    suspend fun delivered(prior: String?, latest: String, stream: Boolean) {
                        val before = Files.readAllLines(log).size
                        val response = ask(prior, latest, stream)
                        val body = response.bodyAsText()
                        val parts = Files.readAllLines(log).drop(before)
                        val result = "Prior=${prior != null}, stream=$stream, parts=${parts.map { it.length }}. $body"
                        assertEquals(HttpStatusCode.OK, response.status, result)
                        assertTrue("Gemini received the tail" in body, result)
                        assertTrue("Hello from Gemini 4 Neon" !in body, result)
                        assertEquals(stream, "message_start" in body)
                        assertTrue(parts.size > 1, result)
                        assertEquals(1, parts.map { it.substringBefore(' ') }.distinct().size)
                        assertEquals(history.length, parts.sumOf { part -> part.count { it == '界' } })
                        val tail = if (latest == marker) marker else question
                        assertTrue(tail in parts.last())
                        assertTrue(parts.dropLast(1).none { tail in it })
                    }
                    delivered(history, question, true)
                    delivered(history, question, false)
                    delivered(history, marker, true)
                    delivered(null, history + question, false)
                    val retry = ask("Earlier work summarized", question, true)
                    assertEquals(HttpStatusCode.OK, retry.status)
                    assertTrue("Gemini received the tail" in retry.bodyAsText())
                }
            }
        }

    @Test
    fun `door relay records main turn provider in SessionSpeeds and ignores subagent turns`() =
        UserHome.within(tempDir.resolve("home-speed")) {
            testApplication {
                val harness = buildHarness()
                harness.providers.publish()
                routing { post("/door/v1/messages") { harness.door.messages(call) } }
                val chatBody =
                    """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,""" +
                        """"stream":true,"messages":[{"role":"user","content":"hi"}]}"""
                try {
                    harness.speeds.ran("sess-door-1", "gpt-5.6-sol", provider = "codex")
                    val mainRes = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(HttpHeaders.UserAgent, "Anthropic/JS 0.39.0")
                        header(SESSION_HEADER, "sess-door-1")
                        contentType(ContentType.Application.Json)
                        setBody(chatBody)
                    }
                    assertEquals(HttpStatusCode.OK, mainRes.status)
                    assertEquals("antigravity", harness.speeds.lastProvider("sess-door-1"))
                    assertEquals("gemini-4-neon", harness.speeds.lastModel("sess-door-1"))

                    harness.speeds.ran("sess-sub", "gpt-5.6-sol", provider = "codex")
                    val subRes = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(HttpHeaders.UserAgent, "Anthropic/JS 0.39.0")
                        header(SESSION_HEADER, "sess-sub")
                        header(AGENT_HEADER, "agent-1")
                        contentType(ContentType.Application.Json)
                        setBody(chatBody)
                    }
                    assertEquals(HttpStatusCode.OK, subRes.status)
                    assertEquals("codex", harness.speeds.lastProvider("sess-sub"))
                } finally {
                    harness.close()
                }
            }
        }

    @Test
    fun `refresh keeps Gemini through an unavailable install and reads the replacement`() =
        UserHome.within(tempDir.resolve("home-refresh")) {
            testApplication {
                val harness = buildHarness()
                harness.use {
                    it.providers.publish()
                    routing { get("/door/v1/models") { harness.door.models(call) } }
                    suspend fun listing(): String = client.get("/door/v1/models") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                    }.bodyAsText()

                    assertTrue("claude-antigravity--gem-4-neon" in listing())
                    val script = tempDir.resolve("test-agent")
                    val parked = Files.move(script, tempDir.resolve("old-agy"))
                    harness.refresh()
                    assertTrue("claude-antigravity--gem-4-neon" in listing())
                    Files.writeString(script, Files.readString(parked).replace("gemini-4-neon", "gemini-4-flash"))
                    assertTrue(script.toFile().setExecutable(true))
                    harness.refresh()
                    val refreshed = listing()
                    assertTrue("claude-antigravity--gem-4-flash" in refreshed, refreshed)
                    assertFalse("claude-antigravity--gem-4-neon" in refreshed, "the model agy dropped: $refreshed")
                }
            }
        }

    @Test
    fun `a cold start keeps the roster through auth required and rejoins after unlock`() =
        UserHome.within(tempDir.resolve("home-cold")) {
            testApplication {
                buildHarness().close()
                val script = tempDir.resolve("test-agent")
                val signedIn = Files.readString(script)
                signOut(script)
                val log = StringBuilder()
                val config = ConfigService(StatePaths(baseOverride = tempDir.resolve("state")))
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val join = AntigravityJoin(
                    config,
                    LogSink { log.append(it) },
                    waiter = Waiter { wait ->
                        if (wait > 0) Files.writeString(script, signedIn.replace("gemini-4-neon", "gemini-4-flash"))
                    },
                    command = listOf(script.toString(), "acp"),
                )
                try {
                    join.restore(scope)
                    assertEquals("gemini-4-neon", join().single().catalog.models.single().id)
                    assertTrue(join.join(scope), log.toString())
                    assertTrue("auth_required" in log && "keeping last known models" in log, log.toString())
                    assertEquals("gemini-4-flash", join().single().catalog.models.single().id)
                } finally {
                    join.close()
                    scope.cancel()
                }
            }
        }

    @Test
    fun `desktop on sets up an account that has only Gemini, on a model Desktop lists`() {
        val home = tempDir.resolve("home-gemini-only")
        UserHome.within(home) {
            DesktopFixtures.within(tempDir.resolve("no-managed.json")) {
                runBlocking {
                    buildHarness().use { harness ->
                        harness.providers.publish()
                        val switch = switchOver(harness, home)

                        val refused = assertInstanceOf(DesktopAct.Refused::class.java, switch.on("gpt-nowhere"))
                        assertTrue("which serves claude-antigravity--gem-4-neon" in refused.why, refused.why)

                        val on = assertInstanceOf(DesktopAct.Done::class.java, switch.on(null))
                        assertTrue(on.default.orEmpty().startsWith("claude-antigravity--gem-4-neon ("), on.default)

                        assertInstanceOf(DesktopAct.Done::class.java, switch.on("claude-antigravity--gem-4-neon"))
                        val kept = assertInstanceOf(DesktopAct.Done::class.java, switch.on(null))
                        assertEquals("claude-antigravity--gem-4-neon (the one chosen the last time)", kept.default)
                    }
                }
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a chat turn of a signed-out agy says the command that signs it in`() =
        UserHome.within(tempDir.resolve("home-signed-out")) {
            testApplication {
                buildHarness().use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    signOut(tempDir.resolve("test-agent"))

                    val reply = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,""" +
                                """"stream":true,"messages":[{"role":"user","content":"hi"}]}""",
                        )
                    }.bodyAsText()

                    assertTrue("Run agy acp --login, then send the message again." in reply, reply)
                }
            }
        }

    /** `splice desktop`'s switch over [harness]'s providers, with Claude Desktop's folders under [home]. */
    private fun switchOver(harness: Harness, home: Path): DesktopSwitch {
        val env = EnvReader { key -> home.toString().takeIf { key == "HOME" } }
        val statePaths = StatePaths(baseOverride = tempDir.resolve("state"))
        val log = LogSink {}
        val records = DesktopRecords(statePaths.desktopFile, log)
        val app = DesktopAppMode(
            records,
            DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux")),
            DesktopPrograms(statePaths.stateDir, env),
        )
        val tidy = DesktopSettingsTidy(DesktopSettingsFile(), records, { false }, log)
        val door = "http://127.0.0.1:3096/door"
        val runtime = DesktopRuntime(app) { true }
        return DesktopSwitch(harness.providers, records, harness.desktopKey, door, runtime, tidy, log)
    }

    /** Makes the agy at [script] answer the handshake as one signed in to no Google account does. */
    private fun signOut(script: Path) {
        Files.writeString(
            script,
            "#!/bin/sh\nread -r line\necho '{\"jsonrpc\":\"2.0\",\"id\":1," +
                "\"error\":{\"code\":-32000,\"message\":\"Authentication required\"}}'\n",
        )
    }

    @Test
    fun `Gemini sees the hooked tool and reads its answer without a client tool turn`() =
        UserHome.within(tempDir.resolve("home-mode")) {
            testApplication {
                buildHarness(mode = GeminiTestMode(tempDir)).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    suspend fun ask(session: String, tool: String = "Read") = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(SESSION_HEADER, session)
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                """"tools":[{"name":"$tool","input_schema":{"type":"object"}}],""" +
                                """"messages":[{"role":"user","content":"check-mode"}]}""",
                        )
                    }

                    val events = ask("alpha").bodyAsText()
                    assertTrue("notice-alpha:answer-alpha" in events, events)
                    assertTrue("tool_use" !in events && "event: message_stop" in events, events)
                    for (session in listOf("denied", "remove")) {
                        val hidden = ask(session).bodyAsText()
                        assertTrue("not-offered" in hidden && "tool_use" !in hidden, hidden)
                    }
                    val clientTool = ask("client", "mcp__example__read").bodyAsText()
                    assertTrue("tool_use" in clientTool && "answer-client" !in clientTool, clientTool)
                    assertEquals(HttpStatusCode.BadRequest, ask("refuse").status)
                }
            }
        }

    // Jan 1, 2027: a door tool's handler ran in the scope the daemon ends with its background work. A handover closes
    // that work while the chats it keeps still answer, so a kept reply's next call of the tool was cancelled there.
    @Test
    fun `a reply kept through a handover reads the answer of a tool it calls afterwards`() =
        UserHome.within(tempDir.resolve("home-handover")) {
            testApplication {
                val signals = Files.createDirectory(tempDir.resolve("signals"))
                buildHarness(mode = GeminiTestMode(tempDir)).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }
                    val asked = signals.fileSystem.newWatchService()
                    signals.register(asked, ENTRY_CREATE)
                    coroutineScope {
                        val reply = async(Dispatchers.IO) {
                            client.post("/door/v1/messages") {
                                header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                                header(SESSION_HEADER, "kept")
                                contentType(ContentType.Application.Json)
                                setBody(
                                    """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                        """"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
                                        """"messages":[{"role":"user","content":"check-mode after-handover"}]}""",
                                )
                            }.bodyAsText()
                        }
                        val calling = asked.use { it.poll(30, TimeUnit.SECONDS) }
                        assertTrue(calling != null, "agy did not reach the call of the mode's tool")
                        assertTrue(harness.handOver() > 0, "the handover keeps the reply that is answering")
                        Files.createFile(signals.resolve("handed-over"))
                        val events = reply.await()
                        assertTrue("notice-kept:answer-kept" in events, events)
                        assertTrue("tool_use" !in events && "event: message_stop" in events, events)
                    }
                }
            }
        }

    // Where the vendor's agent owns the loop a mode's tool has the mode's time limit too (docs/specs/harness.md,
    // decision 14). The handler here waits for what never comes: the model reads that it did not answer, and the
    // handler is interrupted, so the thread it blocked comes back.
    @Test
    fun `a door tool that never answers is given up at its mode's time limit, and its handler is interrupted`() =
        UserHome.within(tempDir.resolve("home-slow")) {
            testApplication {
                val mode = GeminiTestMode(tempDir, ToolLimits(timeoutS = 1))
                buildHarness(mode = mode).use { harness ->
                    harness.providers.publish()
                    routing { post("/door/v1/messages") { harness.door.messages(call) } }

                    val events = client.post("/door/v1/messages") {
                        header(HttpHeaders.Authorization, "Bearer ${harness.desktopKey.get()}")
                        header(SESSION_HEADER, "slow")
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"model":"claude-antigravity--gem-4-neon","max_tokens":128,"stream":true,""" +
                                """"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
                                """"messages":[{"role":"user","content":"check-mode slow-tool"}]}""",
                        )
                    }.bodyAsText()

                    assertTrue("example: read did not answer within its time limit of 1 s" in events, events)
                    assertTrue("event: message_stop" in events, events)
                    val ended = mode.waited.get(10, TimeUnit.SECONDS)
                    assertTrue(ended.startsWith("interrupted"), "the handler was not interrupted: it $ended")
                }
            }
        }

    private suspend fun buildHarness(delayedInstall: Boolean = false, mode: GeminiTestMode? = null): Harness {
        val script = tempDir.resolve("test-agent")
        if (!delayedInstall) writeFakeAgy(script)
        val log = LogSink {}
        val statePaths = StatePaths(baseOverride = tempDir.resolve("state"))
        val desktopKey = DesktopKey(statePaths.desktopKeyFile, log)
        val records = DesktopRecords(statePaths.desktopFile, log).also { r ->
            r.update { it.copy(on = true) }
        }
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val provider = AntigravityJoin(
            ConfigService(statePaths),
            log,
            policies = mode?.policies,
            modes = mode?.direct(),
            waiter = Waiter { delay -> if (delay > 0 && delayedInstall) writeFakeAgy(script) },
            command = listOf(script.toString(), "acp"),
        )
        val serving = ServingProviders { emptyList() }
        assertTrue(provider.join(engineScope), "Gemini did not join after startup")
        val published = PublishedCatalog(CatalogFile(statePaths.modelCatalogFile, log), Dispatchers.IO)
        val providers = DesktopProviders(
            serving = serving,
            desktopOnly = provider,
            aliases = SelectorAliases(emptyList()),
            published = published,
        )
        val terminal = TerminalDoor(Topology(), statePaths, log)
        val (_, terminalCaller) = terminal.open(providers, "http://127.0.0.1:3096/door")
        val launchSpec = requireNotNull(terminal.launch())
        val termToken = requireNotNull(launchSpec.env["ANTHROPIC_AUTH_TOKEN"])
        val speeds = SessionSpeeds()
        val door = DesktopDoor(
            callers = listOf(DesktopCaller(desktopKey, records, log), terminalCaller),
            providers = providers,
            sessionSpeeds = speeds,
        )
        return Harness(door, providers, desktopKey, termToken, speeds, provider, engineScope)
    }

    private fun writeFakeAgy(script: Path) {
        Files.writeString(
            script,
            """
            #!/usr/bin/env bash
            set -euo pipefail
            [[ "$1" == acp ]]
            # Both the roster probe and a new chat must be excluded before the child reads its first request.
            [[ -f .seatd-no-mirror && ! -s .seatd-no-mirror ]]
            while IFS= read -r line; do
              if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
              elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
                url=${'$'}(echo "${'$'}line" | sed -n 's/.*"url":"\([^"]*\)".*/\1/p')
                auth=${'$'}(echo "${'$'}line" | sed -n 's/.*"value":"\(Bearer [^"]*\)".*/\1/p')
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-door\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gemini-4-neon\",\"options\":[{\"value\":\"gemini-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
                echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-door","update":{"sessionUpdate":"usage_update","used":0,"size":1048576}}}'
              elif [[ "${'$'}line" == *'"method":"session/cancel"'* ]]; then
                : > "$tempDir/signals/cancelled"
              elif [[ "${'$'}line" == *'"method":"session/close"'* ]]; then
                echo '{"jsonrpc":"2.0","id":3,"result":{}}'
              elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
              elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
                [[ "${'$'}line" =~ '"id":'([0-9]+) ]]
                id=${'$'}{BASH_REMATCH[1]}
                reply="Hello from Gemini 4 Neon"
                if [[ -f "$tempDir/large-prompts" ]]; then
                  printf '%s %s\n' "${'$'}${'$'}" "${'$'}line" >> "$tempDir/large-prompts"
                fi
                if [[ "${'$'}line" == *"Keep the tail"* || "${'$'}line" == *"detailed summary of this conversation"* ]]; then
                  reply="Gemini received the tail"
                fi
                if [[ "${'$'}line" == *check-mode* ]]; then
                  rpc() { curl -fsS "${'$'}url" -H "Authorization: ${'$'}auth" -H "Content-Type: application/json" -d "${'$'}1"; }
                  tools=${'$'}(rpc '{"jsonrpc":"2.0","id":4,"method":"tools/list"}')
                  reply=not-offered
                  if [[ "${'$'}tools" == *mcp__example__read* ]]; then
                    notice=${'$'}(echo "${'$'}tools" | sed -n 's/.*"description":"\(notice-[^"]*\)".*/\1/p')
                    if [[ "${'$'}line" == *after-handover* ]]; then
                      : > "$tempDir/signals/asked"
                      until [[ -f "$tempDir/signals/handed-over" ]]; do sleep 0.05; done
                    fi
                    action=inbox
                    if [[ "${'$'}line" == *slow-tool* ]]; then action=wait; fi
                    answer=${'$'}(rpc '{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"mcp__example__read","arguments":{"action":"'"${'$'}action"'"}}}')
                    reply="${'$'}notice:${'$'}(echo "${'$'}answer" | sed -n 's/.*"text":"\([^"]*\)".*/\1/p')"
                  fi
                fi
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-door\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"${'$'}reply\"}}}}"
                if [[ "${'$'}line" == *hold-open* ]]; then continue; fi
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":8,\"outputTokens\":6}}}"
              fi
            done
            """.trimIndent() + "\n",
        )
        assertTrue(script.toFile().setExecutable(true))
    }

    private class Harness(
        val door: DesktopDoor,
        val providers: DesktopProviders,
        val desktopKey: DesktopKey,
        val termToken: String,
        val speeds: SessionSpeeds,
        private val provider: AntigravityJoin,
        private val scope: CoroutineScope,
    ) : AutoCloseable {
        suspend fun refresh() {
            if (provider.refresh(scope)) providers.publish()
        }

        /** What a daemon that hands over does here: the chats that are answering are kept, and the background work
         *  ends. How many replies were kept. */
        fun handOver(): Int = provider.retire().also { scope.cancel() }

        override fun close() {
            provider.close()
            scope.cancel()
        }
    }
}
