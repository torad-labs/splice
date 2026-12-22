// A context_window edit to splice.toml on a door nothing reads, end to end on a daemon over a fixture home: no request
// comes in after the edit, and the daemon's own credential beat reads the file again, so Claude Desktop's model list
// (inferenceModels in the configuration of Claude (Splice), which Desktop reads at launch) and the door's
// GET /door/v1/models both carry the new window. Here it takes Claude Opus past 1M tokens, which Desktop's list says as
// supports1m.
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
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
import java.nio.file.attribute.FileTime
import java.util.concurrent.Executors

/** An Anthropic Messages provider whose list names one model, Claude Opus 5.5. */
private class OpusProvider {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { exchange ->
            val _ = exchange.requestBody.readBytes()
            val body = """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

class DoorWindowEditDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()

    @Test
    fun `a window edit on a door nothing reads reaches Desktop's model list and the door's list`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val env = EnvReader { fixture[it] }
        val provider = OpusProvider()
        val key = tmp.resolve("anthropic.json").also { Files.writeString(it, """{"api_key":"sk-fixture"}""") }
        val file = tmp.resolve("splice.toml")
        val boot = toml(provider.baseUrl, key, window = 200_000)
        Files.writeString(file, boot)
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
                    runBlocking { edited(paths, desktop, file, boot) }
                }
            }
        } finally {
            provider.stop()
            client.close()
        }
    }

    private suspend fun edited(paths: StatePaths, desktop: Path, file: Path, boot: String) {
        val daemon = Daemon(
            topology = TopologyLoader.parse(boot),
            statePaths = paths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            topologyDigest = TopologyLoader.sha256Hex(boot.toByteArray()),
            topologyPath = file,
        )
        daemon.start()
        try {
            awaitListening(controlPort)
            assertEquals(Opus(supports1m = false, window = 200_000), opus(paths, desktop))

            Files.writeString(file, boot.replace("context_window = 200000", "context_window = 1000000"))
            Files.setLastModifiedTime(file, FileTime.fromMillis(2_000))
            // Nothing reads the door now: only the daemon's own beat can notice the edit.
            var seen: Boolean? = null
            withTimeoutOrNull(WAIT_MS) {
                while (supports1m(desktop).also { seen = it } != true) delay(POLL_MS)
            } ?: fail<Unit>("Desktop's model list never took the edited window within ${WAIT_MS}ms; supports1m $seen")
            assertEquals(Opus(supports1m = true, window = 1_000_000), opus(paths, desktop))
        } finally {
            daemon.stop()
        }
    }

    /** What Desktop's model list says of Claude Opus 5.5, and the window the door's GET /door/v1/models gives it
     *  when Desktop asks with its key (gateway discovery, the list a running Desktop reads). */
    private data class Opus(val supports1m: Boolean, val window: Long)

    private suspend fun opus(paths: StatePaths, desktop: Path): Opus {
        val key = DesktopKey(paths.desktopKeyFile) {}.get()
        val answer = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
            header("Authorization", "Bearer $key")
        }
        assertEquals(200, answer.status.value, answer.bodyAsText())
        // Read as discovery reads a model list (ListedRows, ListedWindows).
        val rows = ListedRows.of(json.parseToJsonElement(answer.bodyAsText())).orEmpty()
        val row = rows.single { ListedRows.id(it) == OPUS }
        return Opus(supports1m(desktop) == true, checkNotNull(ListedWindows.context(row)) { "no window in $row" })
    }

    /** Whether Desktop's model list gives Claude Opus 5.5 its 1M variant; null while the list does not name it. */
    private fun supports1m(desktop: Path): Boolean? {
        val config = json.parseToJsonElement(Files.readString(desktop)).jsonObject
        val opus = config["inferenceModels"]?.jsonArray?.map { it.jsonObject }
            ?.firstOrNull { it.getValue("name").jsonPrimitive.content == OPUS }
            ?: return null
        return opus.flag("supports1m")
    }

    private fun JsonObject.flag(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull ?: false

    private fun toml(base: String, key: Path, window: Long): String = """
        [daemon]
        control_port = $controlPort

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "$base"
        auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
        [[providers.anthropic.models]]
        id = "$OPUS"
        context_window = $window
    """.trimIndent()
}

private const val OPUS = "claude-opus-5-5"
private const val OK = 200

// How long the daemon's beat (every 2 s) may take to publish the edited window, and how often the test looks.
private const val WAIT_MS = 20_000L
private const val POLL_MS = 100L
