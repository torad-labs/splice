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
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.AntigravityJoin
import splice.app.provider.ServingProviders
import splice.core.client.AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.topology.Topology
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
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

class DesktopDoorAntigravityTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `Desktop Chat and its Code host loop reach agy while terminal callers cannot`() =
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
                    suspend fun hostPost(path: String, key: String) = client.post("/door/v1/messages$path") {
                        header(HttpHeaders.Authorization, "Bearer $key")
                        header(HttpHeaders.UserAgent, "claude-cli/2.1.358 (external, cli)")
                        header("x-app", "cli")
                        header(SESSION_HEADER, "desktop-project")
                        contentType(ContentType.Application.Json)
                        setBody(hostBody)
                    }

                    val key = harness.desktopKey.get()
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
                val door = ServingProviders { emptyList() }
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
                    join.restore(scope, door)
                    assertEquals("gemini-4-neon", join().single().catalog.models.single().id)
                    assertTrue(join.join(scope, door), log.toString())
                    assertTrue("auth_required" in log && "keeping last known models" in log, log.toString())
                    assertEquals("gemini-4-flash", join().single().catalog.models.single().id)
                } finally {
                    join.close()
                    scope.cancel()
                }
            }
        }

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

    /** Makes the agy at [script] answer the handshake as one signed in to no Google account does. */
    private fun signOut(script: Path) {
        Files.writeString(
            script,
            "#!/bin/sh\nread -r line\necho '{\"jsonrpc\":\"2.0\",\"id\":1," +
                "\"error\":{\"code\":-32000,\"message\":\"Authentication required\"}}'\n",
        )
    }

    private suspend fun buildHarness(delayedInstall: Boolean = false): Harness {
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
            waiter = Waiter { delay -> if (delay > 0 && delayedInstall) writeFakeAgy(script) },
            command = listOf(script.toString(), "acp"),
        )
        val serving = ServingProviders { emptyList() }
        assertTrue(provider.join(engineScope, serving), "Gemini did not join after startup")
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
            while IFS= read -r line; do
              if [[ "${'$'}line" == *'"method":"initialize"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"protocolVersion\":1,\"agentCapabilities\":{\"promptCapabilities\":{\"image\":true}}}}"
              elif [[ "${'$'}line" == *'"method":"session/new"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"sessionId\":\"sess-door\",\"configOptions\":[{\"id\":\"model\",\"currentValue\":\"gemini-4-neon\",\"options\":[{\"value\":\"gemini-4-neon\",\"name\":\"Gemini 4 Neon\"}]}]}}"
                echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-door","update":{"sessionUpdate":"usage_update","used":0,"size":1048576}}}'
              elif [[ "${'$'}line" == *'"method":"session/close"'* ]]; then
                echo '{"jsonrpc":"2.0","id":3,"result":{}}'
              elif [[ "${'$'}line" == *'"method":"session/set_config_option"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{}}"
              elif [[ "${'$'}line" == *'"method":"session/prompt"'* ]]; then
                id=${'$'}(echo "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
                echo "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"sess-door\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Hello from Gemini 4 Neon\"}}}}"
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
            if (provider.refresh(scope, ServingProviders { emptyList() })) providers.publish()
        }

        override fun close() {
            provider.close()
            scope.cancel()
        }
    }
}
