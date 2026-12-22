// A local provider the gateway serves with no head of its own, end to end on a daemon over a fixture home: its runtime
// reloads its model with a bigger context while nothing reads the door, and the daemon's own watch of the runtime
// carries the new window to the door's GET /door/v1/models as Claude Desktop reads it, and to Desktop's model list
// (inferenceModels in the configuration of Claude (Splice), which Desktop reads at launch). `[desktop] code_window_1m`
// is the bar a model's window must reach for Desktop to offer its 1M variant, so the list says the move as supports1m.
// Until Dec 15, 2026 the watch refreshed heads alone, and such a provider kept the window its runtime served at boot.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.config.UserHome
import splice.core.model.ListedRows
import splice.core.model.ListedWindows
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.record.DesktopKey
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.setup.beside.SideBySideDesktop
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

/** An Ollama runtime on loopback whose one model, `boreal`, is loaded with [window] tokens of context. */
private class ReloadingRuntime {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @Volatile
    var window = BOOT_WINDOW

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

    init {
        server.createContext("/") { exchange ->
            val _ = exchange.requestBody.readBytes()
            val body = when ("${exchange.requestMethod} ${exchange.requestURI.path}") {
                "GET /api/version" -> """{"version":"synthetic"}"""
                "GET /v1/models" -> """{"data":[{"id":"boreal"}]}"""
                "GET /api/ps" -> """{"models":[{"name":"boreal","context_length":$window}]}"""
                "POST /api/show" -> """{"model_info":{"boreal.context_length":131072}}"""
                else -> null
            }
            val bytes = (body ?: "{}").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (body == null) NOT_FOUND else OK, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    fun stop() = server.stop(0)
}

class DoorLocalWindowDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()

    @Test
    fun `a headless local provider's runtime moving its window reaches Desktop's model list and the door's list`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val env = EnvReader { fixture[it] }
        val runtime = ReloadingRuntime()
        val key = tmp.resolve("key.json").also { Files.writeString(it, """{"api_key":"local-key"}""") }
        try {
            UserHome.within(home) {
                DesktopFixtures.within(tmp.resolve("etc/managed-settings.json")) {
                    // Claude (Splice) set up on the door before the daemon starts, as `splice launch claude-desktop`
                    // leaves it: the configuration the daemon writes Desktop's model list into.
                    val profile = SideBySideDesktop(
                        env = env,
                        out = TerminalOutput {},
                        err = TerminalOutput {},
                        daemon = { false },
                    )
                        .prepareProfile("http://127.0.0.1:$controlPort/door")
                    val desktop = profile.resolve("Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json")
                    val paths = StatePaths(baseOverride = tmp.resolve("state"), envReader = env)
                    runBlocking { reloaded(paths, desktop, runtime, toml(runtime.baseUrl, key)) }
                }
            }
        } finally {
            runtime.stop()
            client.close()
        }
    }

    private suspend fun reloaded(paths: StatePaths, desktop: Path, runtime: ReloadingRuntime, boot: String) {
        val daemon = Daemon(topology = TopologyLoader.parse(boot), statePaths = paths, log = {})
        daemon.start()
        try {
            awaitListening(controlPort)
            awaitSupports1m(desktop, expected = false)
            assertEquals(Boreal(supports1m = false, window = BOOT_WINDOW), boreal(paths, desktop))

            // Nothing reads the door now: the daemon's watch of the runtime (every 5 s) reads the new window, and the
            // drift check on its credential beat (every 2 s) publishes it.
            runtime.window = RELOADED_WINDOW
            awaitSupports1m(desktop, expected = true)
            assertEquals(Boreal(supports1m = true, window = RELOADED_WINDOW), boreal(paths, desktop))
        } finally {
            daemon.stop()
        }
    }

    /** What Desktop's model list says of boreal, and the window the door's GET /door/v1/models gives it when Desktop
     *  asks with its key (gateway discovery, the list a running Desktop reads). */
    private data class Boreal(val supports1m: Boolean, val window: Long)

    private suspend fun boreal(paths: StatePaths, desktop: Path): Boreal {
        val key = DesktopKey(paths.desktopKeyFile) {}.get()
        val answer = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
            header("Authorization", "Bearer $key")
        }
        assertEquals(200, answer.status.value, answer.bodyAsText())
        // Read as discovery reads a model list (ListedRows, ListedWindows).
        val row = ListedRows.of(json.parseToJsonElement(answer.bodyAsText())).orEmpty().single()
        return Boreal(supports1m(desktop) == true, checkNotNull(ListedWindows.context(row)) { "no window in $row" })
    }

    /** Waits for Desktop's model list to name boreal with [expected] as its 1M variant. */
    private suspend fun awaitSupports1m(desktop: Path, expected: Boolean) {
        var seen: Boolean? = null
        withTimeoutOrNull(WAIT_MS) {
            while (supports1m(desktop).also { seen = it } != expected) delay(POLL_MS)
        } ?: fail<Unit>("Desktop's model list never said supports1m $expected within ${WAIT_MS}ms; it said $seen")
    }

    /** Whether Desktop's model list gives its one model a 1M variant; null while the list names no model. */
    private fun supports1m(desktop: Path): Boolean? {
        val config = json.parseToJsonElement(Files.readString(desktop)).jsonObject
        val model = config["inferenceModels"]?.jsonArray?.singleOrNull()?.jsonObject ?: return null
        return model["supports1m"]?.jsonPrimitive?.booleanOrNull ?: false
    }

    private fun toml(base: String, key: Path): String = """
        [daemon]
        control_port = $controlPort

        [desktop]
        code_window_1m = $RELOADED_WINDOW

        [providers.chat]
        dialect = "openai-chat"
        base_url = "$base"
        auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
        pinned_model = "@first"
        local = true
        discovery = { local = true }
    """.trimIndent()
}

// The window the runtime serves at boot, and the one it reloads with: the bar `[desktop] code_window_1m` sets for
// Desktop's 1M variant, so the list says it.
private const val BOOT_WINDOW = 8_192L
private const val RELOADED_WINDOW = 32_768L

// How long the daemon's watch (every 5 s) may take to publish the reloaded window, and how often the test looks.
private const val WAIT_MS = 20_000L
private const val POLL_MS = 100L

private const val OK = 200
private const val NOT_FOUND = 404
