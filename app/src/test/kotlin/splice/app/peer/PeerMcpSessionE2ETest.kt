// NEW: Dec 16, 2026 — what a session sees from its `splice-peers` server, end to end: a live daemon, the installed
// launcher run as `splice peer mcp` under a stand-in harness process, and MCP spoken over that child's stdin and
// stdout as Claude Code speaks it. Each harness gets its own peer from its own process ancestry, never from what a
// tool call says; a harness no peer is registered to is told it is unavailable; a message one session sends reaches
// the other under the sender's name; and closing stdin ends the server, as a session that ends closes it. The launcher
// relays the session to the daemon with no JVM under the session; the JVM bridge it falls back to answers the same.
package splice.app.peer

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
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
    private lateinit var peerHost: ProcessHandle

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

    private fun sessions(tmp: Path, extra: Map<String, String>, bridge: (Harness) -> Unit) =
        withDaemon(tmp) { mgmt, env ->
            Harness(env + extra, tmp.resolve("alice")).use { alice ->
                Harness(env + extra, tmp.resolve("bob")).use { bob ->
                    Harness(env + extra, tmp.resolve("stranger")).use { stranger ->
                        register(mgmt, "alice", alice)
                        register(mgmt, "bob", bob)
                        peerHost = startedPeerHost()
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
        assertTrue("hello from bob" in delivered && "bob" in delivered, delivered)

        val refused = stranger.call(1, "list_peers", "{}")
        assertEquals("unavailable", refused.field("status"), refused.toString())

        bridge(alice)
        alice.close()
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
        harness.key = Files.readString(Path.of(json.parseToJsonElement(text).jsonObject.field("keyFile"))).trim()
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
                        peerHost.destroy()
                        peerHost.onExit().get(REPLY_WAIT_S, TimeUnit.SECONDS)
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
        var key: String = ""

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

        fun ended(): Boolean = process.waitFor(REPLY_WAIT_S, TimeUnit.SECONDS)

        /** The JVMs running under this session, by their executables. */
        fun jvms(): List<String> = process.descendants()
            .map { it.info().command().orElse("") }
            .filter { it.substringAfterLast('/') == "java" }
            .toList()

        override fun close() {
            process.outputStream.close()
            if (!process.waitFor(REPLY_WAIT_S, TimeUnit.SECONDS)) process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            reading.shutdownNow()
        }
    }

    private fun JsonObject.result(): JsonObject = getValue("result").jsonObject

    private fun JsonObject.field(key: String): String = getValue(key).jsonPrimitive.content
}
