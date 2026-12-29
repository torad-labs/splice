// The address a server on IPv6 gives a laptop for itself (docs/specs/server-mode.md, F7 and F15), in the profile's
// telemetry relay and in the install script, over real HTTP on `::1`: with a Host header it cannot use it names the
// address the laptop connected to, as a URL spells an IPv6 one, and the commands the script prints can be pasted into
// a shell as they stand.
package splice.server.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.SharedHead
import splice.core.server.SharedHeads
import splice.core.testing.TestPorts
import splice.core.topology.ServerAddress
import splice.core.topology.ServerClient
import splice.core.topology.ServerConfig
import splice.core.topology.ServerTelemetry
import splice.core.util.LogSink
import splice.server.StandInHead
import splice.server.profile.ServerMode
import splice.server.profile.ServerReach
import splice.server.profile.ServerRelay
import splice.server.routes.ServerAnswer
import splice.share.relay.AuthenticatedRelay
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class ServerReachedAddressTest {
    @TempDir lateinit var state: Path

    private val port = TestPorts.reserve()
    private var opened: ServerMode? = null

    @AfterEach
    fun stop() {
        runBlocking { opened?.close() }
    }

    /** A server listening on `::1`, with a client to install and a collector to relay telemetry to. */
    private fun serve(): ServerMode {
        val machine = object : SharedHeads {
            override val machine: String = "gpu-box"

            override fun offered(): List<SharedHead> = listOf(StandInHead(1))
        }
        val config = ServerConfig(
            listen = "[::1]:$port",
            commands = listOf("claude-team"),
            client = ServerClient(downloadUrl = "https://releases.team.example/splice"),
            telemetry = ServerTelemetry(forwardTo = "http://collector.team.example"),
        )
        val key = TurnKey(MgmtKey(StatePaths(baseOverride = state)))
        val reach = ServerReach(ServerRelay(AuthenticatedRelay(key)::open))
        val mode = ServerMode(config, Files.createDirectories(state.resolve("server")), Dispatchers.IO, LogSink {})
        opened = mode
        mode.open(ServerAddress("::1", port), machine, reach, state)
        return mode
    }

    /** The body of `GET` [path] asked with exactly these [headers], a Host no HTTP client would send included. */
    private fun get(path: String, vararg headers: String): String = Socket("::1", port).use { socket ->
        val head = listOf("GET $path HTTP/1.1", *headers, "Connection: close", "", "").joinToString("\r\n")
        socket.getOutputStream().write(head.encodeToByteArray())
        val answer = socket.getInputStream().readBytes().decodeToString()
        assertTrue(answer.startsWith("HTTP/1.1 200 "), answer)
        answer.substringAfter("\r\n\r\n")
    }

    /** [url] is one a client can open, and names the address and port this test connected to. */
    private fun assertReachesHere(url: String) {
        val named = URI(url)
        assertEquals(port, named.port, url)
        assertEquals(InetAddress.getByName("::1"), InetAddress.getByName(named.host), url)
    }

    @Test
    fun `the profile names the relay at a bracketed IPv6 address when the Host header is unusable`() {
        val mode = serve()
        val minted = runBlocking { mode.keyApi.create(buildJsonObject { put("person", "ann@team.example") }) }
        val key = assertInstanceOf(ServerAnswer.Done::class.java, minted).body.getValue("key").jsonPrimitive.content
        val profile = Json.parseToJsonElement(get("/server/profile", "Host: not_a_name", "x-api-key: $key")).jsonObject
        assertReachesHere(profile.getValue("telemetry").jsonObject.getValue("otlp").jsonPrimitive.content)
    }

    @Test
    fun `the install script joins a bracketed IPv6 address when the Host header is unusable`() {
        serve()
        val script = get("/server/install", "Host: not_a_name")
        assertReachesHere(script.lines().single { it.startsWith("server=") }.removeSurrounding("server='", "'"))
    }

    @Test
    fun `the sign-in commands the script prints run as they are in a shell that refuses an unmatched glob`() {
        serve()
        val tools = Files.createDirectories(state.resolve("tools"))
        val bin = state.resolve("new bin")
        val joined = state.resolve("joined")
        // The team mirror's installer, as the script's own curl would fetch it.
        val curl = Files.writeString(
            tools.resolve("curl"),
            $$"""
            #!/bin/sh
            cat <<'INSTALL'
            mkdir -p "$SPLICE_BIN_DIR"
            printf '#!/bin/sh\n[ "$1" = version ] || echo "$*" >> "$JOINED"\n' > "$SPLICE_BIN_DIR/splice"
            chmod +x "$SPLICE_BIN_DIR/splice"
            INSTALL
            """.trimIndent(),
        )
        assertTrue(curl.toFile().setExecutable(true))
        val env = mapOf(
            "PATH" to "$tools:/usr/bin:/bin",
            "SPLICE_BIN_DIR" to "$bin",
            "SPLICE_NONINTERACTIVE" to "1",
            "JOINED" to "$joined",
        )

        val said = run(env, "sh", "-c", get("/server/install", "Host: [::1]:$port"))
        val commands = said.substringAfter("Run:\n")
        run(env, "bash", "-O", "failglob", "-c", "set -e\n$commands")

        val server = "http://[::1]:$port"
        assertEquals(listOf("login $server", "remote add $server"), Files.readAllLines(joined))
    }

    /** What [command] prints, once it ended well. */
    private fun run(env: Map<String, String>, vararg command: String): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment().putAll(env)
        val child = builder.start()
        child.outputStream.close()
        val said = child.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, child.waitFor(), said)
        return said
    }
}
