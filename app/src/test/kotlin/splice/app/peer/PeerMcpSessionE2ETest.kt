// NEW: Dec 16, 2026 — what a session sees from its `splice-peers` server, end to end: a live daemon, the installed
// launcher run as `splice peer mcp` under a stand-in harness process, and MCP spoken over that child's stdin and
// stdout as Claude Code speaks it. Each harness gets its own peer from its own process ancestry, never from what a
// tool call says; a harness no peer is registered to is told it is unavailable; a message one session sends reaches
// the other under the sender's name; and closing stdin ends the server, as a session that ends closes it. The launcher
// relays the session to the daemon with no JVM under the session; the JVM bridge it falls back to answers the same.
package splice.app.peer

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peerhost.PeerRegistrationBody
import splice.sessions.testing.PeerHostFixture
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// why: a cold JVM on the full test classpath can take several seconds to answer its first line on a loaded machine.
private const val REPLY_WAIT_S = 60L

// why: a harness declared in the test's splice.toml whose peers take a message on a command's stdin, so a send
// is delivered and receipted without a Claude Code inbox socket.
private const val HARNESS = "stand-in"

class PeerMcpSessionE2ETest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()
    private val shim: String = requireNotNull(System.getProperty("splice.launchShim")) { "splice.launchShim unset" }
    private lateinit var delivery: Path
    private lateinit var state: Path
    private var peerHost: ProcessHandle? = null

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `each session's splice-peers server speaks as the peer its own process owns, with no JVM of its own`(
        @TempDir tmp: Path,
    ) = sessions(tmp, emptyMap()) { alice ->
        assertEquals(emptyList<String>(), alice.jvms(), "a session's splice-peers server started a JVM")
    }

    @Test
    fun `the JVM bridge a session falls back to speaks the same`(@TempDir tmp: Path) =
        sessions(tmp, mapOf("SPLICE_PEER_MCP" to "jvm")) { alice ->
            assertTrue(alice.jvms().isNotEmpty(), "SPLICE_PEER_MCP=jvm did not run the JVM bridge")
        }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `only a launched client can speak directly and it sends as its own live registration`(@TempDir tmp: Path) =
        withDaemon(tmp) { mgmt, env ->
            Harness(env, tmp.resolve("receiver")).use { receiver ->
                register(mgmt, "receiver", receiver)
                peerHost = startedPeerHost()
                Direct(mgmt, tmp.resolve("home")).exercise()
            }
        }

    private fun sessions(tmp: Path, extra: Map<String, String>, bridge: (Harness) -> Unit) =
        withDaemon(tmp) { mgmt, env ->
            Harness(env + extra, tmp.resolve("alice")).use { alice ->
                Harness(env + extra, tmp.resolve("bob")).use { bob ->
                    Harness(env + extra, tmp.resolve("stranger")).use { stranger ->
                        register(mgmt, "alice", alice)
                        peerHost = startedPeerHost()
                        register(mgmt, "bob", bob)
                        check(alice, bob, stranger, bridge)
                    }
                }
            }
        }

    private suspend fun check(alice: Harness, bob: Harness, stranger: Harness, bridge: (Harness) -> Unit) {
        val init = alice.ask(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
        )
        assertEquals("splice-peers", init.result().getValue("serverInfo").jsonObject.field("name"))
        alice.tell("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        val tools = alice.ask("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
            .result().getValue("tools").jsonArray.map { it.jsonObject.field("name") }
        assertTrue(tools.containsAll(listOf("list_peers", "send_peer_message", "peer_status")), tools.toString())

        assertEquals("alice", alice.call(3, "list_peers", "{}").field("self"))
        assertEquals("bob", bob.call(1, "list_peers", "{}").field("self"))
        // The tool's arguments cannot name a sender: bob's server sends as bob whatever the call says.
        val sent = bob.call(2, "send_peer_message", """{"to":"alice","text":"hello from bob","from":"alice"}""")
        val msgId = sent["msgId"]?.jsonPrimitive?.content
        assertNotNull(msgId, sent.toString())
        val receipt = bob.call(3, "peer_status", """{"msgId":"$msgId"}""")
        assertEquals(msgId, receipt.field("msgId"))
        assertTrue("delivered" in receipt.toString(), receipt.toString())
        val delivered = Files.readString(delivery)
        assertTrue("hello from bob" in delivered && "from-name=\"bob\"" in delivered, delivered)

        val refused = stranger.call(1, "list_peers", "{}")
        assertEquals("unavailable", refused.field("status"), refused.toString())

        bridge(alice)
        alice.endInput()
        assertTrue(alice.ended(), "the server outlived its session's stdin")
    }

    private suspend fun register(mgmt: String, name: String, harness: Harness) {
        val owner = checkNotNull(PeerOwnerProcesses().capture(harness.pid)) { "harness $name has no identity" }
        val body = PeerRegistrationBody().buildOwned(
            name = name,
            values = mapOf("--cwd" to harness.cwd.toString()),
            owner = owner,
            harness = HARNESS,
        )
        val response = client.post("http://127.0.0.1:$controlPort/api/peers") {
            header("Authorization", "Bearer $mgmt")
            header("Content-Type", "application/json")
            setBody(body.toString())
        }
        val text = response.bodyAsText()
        assertTrue(response.status.value in 200..201, text)
        val keyFile = Path.of(json.parseToJsonElement(text).jsonObject.field("keyFile"))
        assertTrue(Files.readString(keyFile).isNotBlank(), "the registration of $name names a key file with no key")
    }

    /** The peer-host process the registrations started. */
    private suspend fun startedPeerHost(): ProcessHandle = withTimeout(REPLY_WAIT_S.seconds) {
        var pid = PeerHostFixture.hostPid(state)
        while (pid == null) {
            delay(50.milliseconds)
            pid = PeerHostFixture.hostPid(state)
        }
        ProcessHandle.of(pid).orElseThrow()
    }

    private fun withDaemon(tmp: Path, test: suspend (String, Map<String, String>) -> Unit) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val config = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        delivery = tmp.resolve("delivered")
        val toml = """
            [daemon]
            control_port = $controlPort

            [harnesses.$HARNESS]
            name = "Stand-in"
            protocol = "acp"
            argv = ["/bin/sh"]

            [harnesses.$HARNESS.peer]
            protocol = "command"
            auto_subscribe = true
            deliver_cmd = ["/bin/sh", "-c", "cat >> \"$0\"", "$delivery"]
        """.trimIndent()
        Files.writeString(config.resolve("splice.toml"), toml)
        // Keep the real peer sockets alongside the fixture, not in another desktop user's /tmp/cc-socks.
        val fixture = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "XDG_RUNTIME_DIR" to Files.createDirectories(tmp.resolve("runtime")).toString(),
        )
        try {
            UserHome.within(home) {
                runBlocking {
                    val statePaths = StatePaths(
                        baseOverride = home.resolve(".splice").resolve("state"),
                        envReader = EnvReader { fixture[it] },
                    )
                    state = statePaths.stateDir
                    val mgmt = MgmtKey(statePaths).get()
                    val daemon = Daemon(
                        topology = TopologyLoader.parse(toml),
                        statePaths = statePaths,
                        log = {},
                        refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                    )
                    daemon.start()
                    try {
                        awaitListening(controlPort)
                        test(mgmt, launcherEnv(tmp, home) + fixture)
                    } finally {
                        daemon.stop()
                        // The peer host is detached to outlive the daemon, and writes under home until it exits.
                        // A test that failed before its first registration started none.
                        peerHost?.let { host ->
                            host.destroy()
                            host.onExit().get(REPLY_WAIT_S, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        } finally {
            client.close()
        }
    }

    /** The launcher's environment: this home, splice's own name, and a java that runs this build's classes for the
     *  jar it is handed, so a launch that starts a JVM starts this build. */
    private fun launcherEnv(tmp: Path, home: Path): Map<String, String> {
        val java = tmp.resolve("java")
        Files.writeString(
            java,
            "#!/bin/sh\n" +
                "while [ \$# -gt 0 ]; do case \$1 in -jar) shift 2; break ;; *) shift ;; esac; done\n" +
                "exec \"\$TEST_JAVA\" -cp \"\$TEST_CP\" splice.app.MainKt \"\$@\"\n",
        )
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwx------"))
        val jar = Files.writeString(tmp.resolve("splice.jar"), "")
        return mapOf(
            "HOME" to home.toString(),
            "PATH" to System.getenv("PATH").orEmpty(),
            "SPLICE_HEAD" to "splice",
            "SPLICE_JAVA" to java.toString(),
            "SPLICE_JAR" to jar.toString(),
            "TEST_JAVA" to ProcessHandle.current().info().command().orElse("java"),
            "TEST_CP" to System.getProperty("java.class.path"),
            "SHIM" to shim,
        )
    }

    /** A real launch for this process and another for a separate HTTP client. Both receive the identical,
     *  credential-free address. The connection, not the launch fields or MCP headers, picks the sender. */
    private inner class Direct(private val mgmt: String, private val home: Path) {
        private val base = "http://127.0.0.1:$controlPort"
        private val pid = ProcessHandle.current().pid()
        private val name = "cc-$pid"
        private val list = rpc("list_peers", """{"from":"receiver","pid":$pid}""")

        suspend fun exercise() {
            val entry = launch(pid)
            assertEquals(setOf("type", "url"), entry.keys)
            assertEquals("http", entry.field("type"))
            val url = entry.field("url")
            assertEquals("$base/mcp/splice-peers/session", url)
            discover(url)
            assertEquals(name, content(post(url, list)).field("self"))
            otherProcess(url, registered = false)
            otherProcess(url, registered = true)
            stdioOverride()
            refused(url)
            send(url)

            val rotate = client.post("$base/api/peers/$name/rotate") {
                header(HttpHeaders.Authorization, "Bearer $mgmt")
            }
            assertEquals(HttpStatusCode.OK, rotate.status, rotate.bodyAsText())
            assertEquals(name, content(post(url, list)).field("self"))
            restrictScope(url)
            val revoke = client.delete("$base/api/peers/$name") { header(HttpHeaders.Authorization, "Bearer $mgmt") }
            assertEquals(HttpStatusCode.OK, revoke.status, revoke.bodyAsText())
            post(url, list, HttpStatusCode.Unauthorized)
        }

        private suspend fun launch(owner: Long): JsonObject {
            val response = client.post("$base/launch/claude-splice") {
                header(HttpHeaders.Authorization, "Bearer $mgmt")
                header("Content-Type", "application/json")
                setBody(buildJsonObject { put("cwd", home.toString()); put("launch", owner.toString()) }.toString())
            }
            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, body)
            val argv = json.parseToJsonElement(body).jsonObject.getValue("argv").jsonArray
            val inline = argv.map { it.jsonPrimitive.content }
                .single { it.startsWith("--mcp-config={") && "\"splice-peers\"" in it }
            val servers = json.parseToJsonElement(inline.substringAfter('=')).jsonObject.getValue("mcpServers")
            return servers.jsonObject.getValue("splice-peers").jsonObject
        }

        private suspend fun discover(url: String) {
            val initialize =
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""
            val init = json.parseToJsonElement(post(url, initialize)).jsonObject.result()
            assertEquals("splice-peers", init.getValue("serverInfo").jsonObject.field("name"))
            val initialized = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
            assertEquals("", post(url, initialized, HttpStatusCode.Accepted))
            val tools = post(url, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
            assertTrue("send_peer_message" in tools, tools)
            assertEquals(HttpStatusCode.MethodNotAllowed, client.get(url).status)
            assertEquals(HttpStatusCode.MethodNotAllowed, client.delete(url).status)
        }

        /** The native sender must publish its own reply address, even when delivering to a command harness. */
        private suspend fun send(url: String) {
            val owner = checkNotNull(PeerOwnerProcesses().capture(pid))
            val sessions = Files.createDirectories(home.resolve(UserHome.CLAUDE_DIR).resolve("sessions"))
            val record = buildJsonObject {
                put("pid", pid)
                put("procStart", owner.procStart)
                put("pidDomain", owner.pidDomain)
                put("sessionId", "direct-session")
                put("messagingSocketPath", home.resolve("native.sock").toString())
            }
            Files.writeString(sessions.resolve("$pid.json"), record.toString())
            val args = """{"to":"receiver","from":"receiver","text":"message over direct MCP"}"""
            val sent = content(post(url, rpc("send_peer_message", args)))
            assertEquals("delivered", sent.field("status"), sent.toString())
            val delivered = Files.readString(delivery)
            assertTrue("message over direct MCP" in delivered && "from-name=\"$name\"" in delivered, delivered)
            val receipt = content(post(url, rpc("peer_status", """{"msgId":"${sent.field("msgId")}"}""")))
            assertEquals("delivered", receipt.field("status"))
        }

        private suspend fun restrictScope(url: String) {
            val limited = PeerRegistrationBody().buildOwned(
                name = name,
                values = mapOf("--cwd" to home.toString(), "--send-to" to "other"),
                owner = checkNotNull(PeerOwnerProcesses().capture(pid)),
                harness = "claude-code",
            )
            val updated = client.post("$base/api/peers") {
                header(HttpHeaders.Authorization, "Bearer $mgmt")
                header(HttpHeaders.ContentType, "application/json")
                setBody(limited.toString())
            }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val send = rpc("send_peer_message", """{"to":"receiver","text":"outside scope"}""")
            assertEquals("the target is outside this peer's sendTo", content(post(url, send)).field("error"))
            assertTrue("outside scope" !in Files.readString(delivery))
        }

        private suspend fun stdioOverride() {
            val child = ProcessBuilder("sh", "-c", "read -r line")
                .also { it.environment()["SPLICE_PEER_MCP"] = "jvm" }
                .start()
            try {
                val entry = launch(child.pid())
                assertEquals("stdio", entry.field("type"))
                assertEquals(listOf("peer", "mcp"), entry.getValue("args").jsonArray.map { it.jsonPrimitive.content })
            } finally {
                child.destroyForcibly().waitFor()
            }
        }

        private suspend fun refused(url: String) {
            val headers = listOf(
                "Origin" to "http://127.0.0.1",
                "Forwarded" to "for=127.0.0.1",
                "X-Forwarded-For" to "127.0.0.1",
                "X-Forwarded-Host" to "localhost",
                "Via" to "1.1 localhost",
                "X-Real-IP" to "127.0.0.1",
                "Authorization" to "Bearer $mgmt",
            )
            for (pair in headers) post(url, list, HttpStatusCode.Forbidden, pair)
            post("$base/mcp/splice-peers", list, HttpStatusCode.Unauthorized)
            post("$base/api/peers/mcp-relay", list, HttpStatusCode.Unauthorized)
        }

        /** A child of the registered process cannot use its parent's authority, even with its PID and headers.
         *  Registering the child in its own right lets the same call identify the child, never its parent. */
        private suspend fun otherProcess(url: String, registered: Boolean) {
            val child = ProcessBuilder(
                "curl", "-q", "--noproxy", "*", "-sS", "-w", "\n%{http_code}",
                "-H", "Content-Type: application/json", "-H", "Mcp-Session-Id: $name",
                "-H", "$SESSION_HEADER: $name", "-H", "$LAUNCH_OWNER_HEADER: $pid",
                "--data-binary", "@-", url,
            ).directory(home.toFile()).start()
            try {
                if (registered) assertEquals(url, launch(child.pid()).field("url"))
                child.outputStream.use { it.write(list.encodeToByteArray()) }
                val reply = child.inputStream.bufferedReader().use { it.readText() }
                assertEquals(0, child.waitFor(), reply)
                assertEquals(if (registered) "200" else "401", reply.substringAfterLast('\n'), reply)
                if (registered) {
                    val sender = content(reply.substringBeforeLast('\n')).field("self")
                    assertEquals("cc-${child.pid()}", sender)
                }
            } finally {
                child.destroyForcibly().waitFor()
            }
        }

        private suspend fun post(
            url: String,
            body: String,
            expected: HttpStatusCode = HttpStatusCode.OK,
            extra: Pair<String, String>? = null,
        ): String {
            val response = client.post(url) {
                header("Content-Type", "application/json")
                header("Accept", "application/json, text/event-stream")
                header("Mcp-Session-Id", "receiver")
                extra?.let { header(it.first, it.second) }
                setBody(body)
            }
            val text = response.bodyAsText()
            assertEquals(expected, response.status, text)
            return text
        }

        private fun rpc(tool: String, args: String): String =
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$tool","arguments":$args}}"""

        private fun content(reply: String): JsonObject {
            val result = json.parseToJsonElement(reply).jsonObject.result()
            val text = result.getValue("content").jsonArray.single().jsonObject.field("text")
            return json.parseToJsonElement(text).jsonObject
        }
    }

    /** A stand-in harness: a shell that runs `splice peer mcp` as its child and stays its parent while it runs. */
    private inner class Harness(env: Map<String, String>, val cwd: Path) : AutoCloseable {
        private val process: Process = ProcessBuilder("sh", "-c", "\"\$SHIM\" peer mcp; exit \$?")
            .directory(Files.createDirectories(cwd).toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .also { builder ->
                builder.environment().clear()
                builder.environment().putAll(env)
            }
            .start()
        private val replies: BufferedReader = process.inputStream.bufferedReader()
        private val reading = Executors.newSingleThreadExecutor()
        val pid: Long = process.pid()

        fun tell(line: String) {
            process.outputStream.write((line + "\n").toByteArray())
            process.outputStream.flush()
        }

        fun ask(line: String): JsonObject {
            tell(line)
            val reply = reading.submit<String?> { replies.readLine() }.get(REPLY_WAIT_S, TimeUnit.SECONDS)
            return json.parseToJsonElement(checkNotNull(reply) { "no reply to $line" }).jsonObject
        }

        /** One tools/call, answered as the JSON object its single text block holds. */
        fun call(id: Int, tool: String, arguments: String): JsonObject {
            val reply = ask(
                """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""",
            )
            val text = reply.result().getValue("content").jsonArray.single().jsonObject.field("text")
            return json.parseToJsonElement(text).jsonObject
        }

        /** Ends the session as Claude Code does, by closing its server's stdin and nothing else. */
        fun endInput() = process.outputStream.close()

        fun ended(): Boolean = process.waitFor(REPLY_WAIT_S, TimeUnit.SECONDS)

        /** The JVMs running under this session, by their executables. */
        fun jvms(): List<String> = process.descendants()
            .map { it.info().command().orElse("") }
            .filter { it.substringAfterLast('/') == "java" }
            .toList()

        override fun close() {
            endInput()
            if (!process.waitFor(REPLY_WAIT_S, TimeUnit.SECONDS)) process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            reading.shutdownNow()
        }
    }

    private fun JsonObject.result(): JsonObject = getValue("result").jsonObject

    private fun JsonObject.field(key: String): String = getValue(key).jsonPrimitive.content
}
