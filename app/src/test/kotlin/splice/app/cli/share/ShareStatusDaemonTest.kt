// End-to-end verification of `splice share status` against a live Daemon:
// 1. Prints gateway-mode env vars (`ANTHROPIC_BASE_URL`, `ANTHROPIC_AUTH_TOKEN`,
//    `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, `ANTHROPIC_MODEL`, `CLAUDE_CODE_MAX_CONTEXT_TOKENS`)
//    instead of stale Mantle variables.
// 2. Reads the real context window from the published catalog (ignoring a stale persisted `claude-lane.json` window,
//    and following live `context_window` edits) with a clean fallback when no account is signed in yet.
// 3. Writes nothing to stderr itself. The LAN address is a fixed one here; that a candidate LAN hostname which misses
//    DNS stays quiet is ShareAddressesTest's, on the resolver that looks them up.
package splice.app.cli.share

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.topology.SHARE_NODE_TOKEN
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.share.command.ShareCommand
import splice.share.server.ShareReach
import splice.share.server.SharedDoorLaunch
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

internal class ShareStatusDaemonTest {
    private val http = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val ansi = Regex("\u001B\\[[;\\d]*m")

    @Test
    fun `share status prints gateway vars, follows the published catalog window, and emits no stderr noise`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val control = TestPorts.reserve()
        val share = TestPorts.reserve()
        val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
        val key = Files.writeString(tmp.resolve("alpha.json"), """{"api_key":"alpha-secret-key"}""")
        val stateDir = tmp.resolve("state")
        val statePaths = StatePaths(baseOverride = stateDir)
        Files.createDirectories(stateDir)
        // Reproduce a machine whose claude-lane.json froze an old 500000 window before the model changed.
        Files.writeString(statePaths.claudeLaneFile, """{"lane":"door","window":500000}""")

        fun toml(window: Long): String = """
            [daemon]
            control_port = $control

            [share]
            enabled = true
            port = $share

            [providers.alpha]
            dialect = "anthropic-passthrough"
            base_url = "${alpha.baseUrl}"
            auth = { kind = "api-key", file = "$key" }

            [[providers.alpha.models]]
            id = "alpha-1"
            context_window = $window
        """.trimIndent() + "\n"

        val configFile = Files.writeString(tmp.resolve("splice.toml"), toml(442_368))
        val daemon = Daemon(
            topology = TopologyLoader.parse(Files.readString(configFile)),
            statePaths = statePaths,
            log = {},
            topologyPath = configFile,
        )
        daemon.start()
        try {
            awaitListening(control, share)
            val launch = readDoorLaunch(share)
            assertEquals(442_368L, launch.window)
            assertEquals("claude-alpha--alpha-1", launch.model)

            val (code, stdout, stderr) = runStatus(configFile)
            assertEquals(0, code, "stdout:\n$stdout\nstderr:\n$stderr")
            assertEquals("", stderr, "expected zero stderr noise")
            assertTrue(stdout.contains("ANTHROPIC_BASE_URL=http://192.168.1.42:$share/door"), stdout)
            assertTrue(stdout.contains("ANTHROPIC_AUTH_TOKEN=$SHARE_NODE_TOKEN"), stdout)
            assertTrue(stdout.contains("CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1"), stdout)
            assertTrue(stdout.contains("ANTHROPIC_MODEL=claude-alpha--alpha-1"), stdout)
            assertTrue(stdout.contains("CLAUDE_CODE_MAX_CONTEXT_TOKENS=442368"), stdout)
            assertFalse(stdout.contains("CLAUDE_CODE_USE_MANTLE"), stdout)
            assertFalse(stdout.contains("ANTHROPIC_BEDROCK_MANTLE_BASE_URL"), stdout)
            assertFalse(stdout.contains("AWS_BEARER_TOKEN_BEDROCK"), stdout)
            assertFalse(stdout.contains("500000"), stdout)

            // Live context_window edit flows through the published catalog to `splice share status`.
            Files.writeString(configFile, toml(262_144))
            Files.setLastModifiedTime(configFile, FileTime.fromMillis(System.currentTimeMillis() + 2_000))
            withTimeout(10_000) {
                while (readDoorLaunch(share).window != 262_144L) delay(POLL_INTERVAL_MS)
            }
            val (afterCode, afterOut, afterErr) = runStatus(configFile)
            assertEquals(0, afterCode, afterOut)
            assertEquals("", afterErr)
            assertTrue(afterOut.contains("CLAUDE_CODE_MAX_CONTEXT_TOKENS=262144"), afterOut)
        } finally {
            daemon.stop()
            alpha.stop()
        }
    }

    @Test
    fun `share status omits ANTHROPIC_MODEL and falls back to 200000 when no provider is served`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val control = TestPorts.reserve()
        val share = TestPorts.reserve()
        val toml = """
            [daemon]
            control_port = $control

            [share]
            enabled = true
            port = $share
        """.trimIndent() + "\n"
        val configFile = Files.writeString(tmp.resolve("splice.toml"), toml)
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = StatePaths(baseOverride = tmp.resolve("state")),
            log = {},
            topologyPath = configFile,
        )
        daemon.start()
        try {
            awaitListening(control, share)
            val launch = readDoorLaunch(share)
            assertNull(launch.model)
            assertEquals(200_000L, launch.window)

            val (code, stdout, stderr) = runStatus(configFile)
            assertEquals(0, code, "stdout:\n$stdout\nstderr:\n$stderr")
            assertEquals("", stderr)
            assertTrue(stdout.contains("ANTHROPIC_BASE_URL=http://192.168.1.42:$share/door"), stdout)
            assertTrue(stdout.contains("ANTHROPIC_AUTH_TOKEN=$SHARE_NODE_TOKEN"), stdout)
            assertTrue(stdout.contains("CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1"), stdout)
            assertTrue(stdout.contains("CLAUDE_CODE_MAX_CONTEXT_TOKENS=200000"), stdout)
            assertFalse(stdout.contains("ANTHROPIC_MODEL="), stdout)
            assertFalse(stdout.contains("CLAUDE_CODE_USE_MANTLE"), stdout)
        } finally {
            daemon.stop()
        }
    }

    private fun readDoorLaunch(sharePort: Int): SharedDoorLaunch {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$sharePort/door/launch")).GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        return json.decodeFromString(SharedDoorLaunch.serializer(), response.body())
    }

    private suspend fun runStatus(configFile: Path): Triple<Int, String, String> {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val env = EnvReader { name -> if (name == "SPLICE_CONFIG") configFile.toString() else null }
        val command = ShareCommand(
            out = TerminalOutput { out += it },
            err = TerminalOutput { err += it },
            env = env,
            restarts = { error("status restarts nothing") },
            reachOf = { cfg, _, _ ->
                val server = "http://192.168.1.42:${cfg.port}"
                ShareReach(server, listOf(server))
            },
        )
        val code = command.run(listOf("status"))
        return Triple(code, out.joinToString("\n").replace(ansi, ""), err.joinToString("\n").replace(ansi, ""))
    }
}

private const val POLL_INTERVAL_MS = 50L
