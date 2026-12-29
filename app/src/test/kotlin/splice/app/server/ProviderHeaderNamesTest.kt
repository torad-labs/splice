// A provider's `extra_headers` go by the names an operator wrote, however TOML let them be quoted and whatever their
// case: what a provider's own server gets from a real daemon, and what `splice check-config` says of a login among them.
package splice.app.server

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.server.command.ServerCommand
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

private const val COMPLETION =
    """{"choices":[{"index":0,"message":{"role":"assistant","content":"hi"}}],"usage":{"prompt_tokens":3}}"""
private const val CHAT = """{"model":"demo-1","messages":[{"role":"user","content":"hi"}]}"""

class ProviderHeaderNamesTest {
    /** Each completion the provider's server got: its headers by lowercased name, every value of each. */
    private val completions = CopyOnWriteArrayList<Map<String, List<String>>>()

    private fun provider(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                it.requestBody.use { body -> body.readBytes() }
                if (it.requestURI.path.endsWith("/chat/completions")) {
                    completions += it.requestHeaders.entries.associate { (name, all) -> name.lowercase() to all }
                }
                val answer = COMPLETION.toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, answer.size.toLong())
                it.responseBody.write(answer)
            }
        }
        start()
    }

    /** A completion asked of the server at [listen] with [key], once its door is open. */
    private fun complete(listen: Int, key: String) = runBlocking {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/box/v1/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
            .POST(HttpRequest.BodyPublishers.ofString(CHAT))
            .build()
        val http = HttpClient.newHttpClient()
        withTimeout(10_000) {
            while (http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode() != 200) {
                delay(50.milliseconds)
            }
        }
    }

    @Test
    fun `a provider's server gets each header once, by its bare name, and a Via of the operator's own alone`(
        @TempDir tmp: Path,
    ) {
        val box = provider()
        val control = TestPorts.reserve()
        val listen = TestPorts.reserve()
        val keyFile = Files.writeString(tmp.resolve("box.key"), "synthetic-box-key")
        val toml = """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$listen"
            commands = ["box"]

            [providers.box]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:${box.address.port}/v1"
            local = true
            auth = { kind = "api-key", file = "$keyFile" }
            send_version = true

            [providers.box.extra_headers]
            via = "1.1 acme-edge"
            'x-literal-lane' = "blue"
            "x-basic-lane" = "green"

            [[providers.box.models]]
            id = "demo-1"
            context_window = 131072
        """.trimIndent() + "\n"
        val config = Files.writeString(tmp.resolve("splice.toml"), toml)
        val state = tmp.resolve("state")
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = StatePaths(baseOverride = state),
            log = {},
            topologyPath = config,
        )
        try {
            runBlocking { daemon.start() }
            awaitListening(control, listen)
            val vars = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "$state", "HOME" to "$tmp")
            val printed = StringBuilder()
            val made = ServerCommand(
                TerminalOutput { printed.appendLine(it) },
                TerminalOutput { },
                EnvReader { vars[it] },
            ).run(listOf("key", "create", "--person", "ola@example.com"))
            assertEquals(0, made, printed.toString())
            complete(listen, printed.lines().first())

            val sent = completions.last()
            assertEquals(listOf("blue"), sent["x-literal-lane"], "$sent")
            assertEquals(listOf("green"), sent["x-basic-lane"], "$sent")
            assertEquals(listOf("1.1 acme-edge"), sent["via"], "$sent")
            assertTrue("x-splice-client" in sent, "the version still rides beside the operator's Via: $sent")
        } finally {
            runBlocking { daemon.stop() }
            box.stop(0)
        }
    }

    @Test
    fun `a login written with a literal key is refused where the caller's own login is forwarded`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val config = Files.writeString(
            tmp.resolve("splice.toml"),
            """
            [providers.acme]
            dialect = "anthropic-passthrough"
            base_url = "https://acme.invalid"
            auth = { kind = "client" }

            [providers.acme.extra_headers]
            'Authorization' = "synthetic"
            """.trimIndent() + "\n",
        )
        val said = tmp.resolve("check.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "check-config",
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(said.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            put("SPLICE_CONFIG", config.toString())
        }
        val exit = builder.start().waitFor()
        val text = Files.readString(said)
        assertEquals(CONFIG_REFUSED_EXIT, exit, text)
        assertTrue("client auth cannot configure Authorization" in text, text)
    }
}
