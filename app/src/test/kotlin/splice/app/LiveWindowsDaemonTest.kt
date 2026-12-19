// NEW: V4-162 — the wiring pin: a real Daemon, booted from a splice.toml on disk, follows a
// context_window edit to that file with no restart, on every surface that serves a window.
//
//   /health        topologyDigest moves to the edited bytes and topologyStale stays false, so
//                  `splice doctor` finds nothing to restart for; a port edit still reads stale;
//   POST /launch   plants the head's own window as CLAUDE_CODE_MAX_CONTEXT_TOKENS, the one its turns already
//                  name to the gateway (x-splice-client-window), so the edit reaches the next launch, as it did on
//                  0.6.4 (upgrade, Nov 24, 2026: head-catalog had planted the door's one window there instead);
//   /api/models    the console's models page shows the edited window;
//   the door       the published catalog (`/api/models`' models, model-catalog.json) and the door's discovery carry
//                  it too, with a head on the provider and with none: the gateway serves the provider, and until
//                  Dec 15, 2026 only heads followed the file, so the door kept the boot window until a restart. A
//                  window a local runtime starts serving reaches them the same way.
//
// Each of those has a unit test beside it; this one fails if Daemon stops ATTACHING the watcher to
// the catalog it hands the head or the gateway's provider, stops publishing the catalog again when a
// window moves, or stops handing ControlPlane the running digest.
package splice.app

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.record.DesktopKey
import splice.core.model.ListedRows
import splice.core.model.ListedWindows
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class LiveWindowsDaemonTest {

    @TempDir
    lateinit var tmp: Path

    private val client = HttpClient(CIO)
    private val controlPort = TestPorts.reserve()
    private val headPort = TestPorts.reserve()
    private val upstreamPort = TestPorts.reserve()

    // local = false: the base_url is loopback, and this pin is about the wiring, not the runtime
    // question TopologyWindowsTest pins.
    private fun toml(window: Long, port: Int = headPort): String = provider(window) + """

        [heads.chat]
        provider = "chat"
        port = $port
        discovery_prefix = "claude-chat--"
        pinned_model = "boreal"
        claude = { command = "claude-chat", config_dir = '${tmp.resolve(".claude-chat")}' }
    """.trimIndent()

    // The provider alone: a splice.toml with no heads, which the gateway serves on its own.
    private fun provider(window: Long): String = """
        [daemon]
        control_port = $controlPort

        [providers.chat]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:$upstreamPort/v1"
        auth = { kind = "api-key", file = '${tmp.resolve("key.json")}' }
        local = false

        [[providers.chat.models]]
        id = "boreal"
        label = "Boreal"
        context_window = $window
    """.trimIndent()

    @Test
    fun `a context_window edit reaches health, the models page and the head's next launch`() = runBlocking {
        Files.writeString(tmp.resolve("key.json"), """{"api_key":"chat-key"}""")
        val file = tmp.resolve("splice.toml")
        val boot = toml(131_072)
        Files.writeString(file, boot)
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        val key = MgmtKey(statePaths).get()
        desktopOn(statePaths)
        val daemon = Daemon(
            topology = TopologyLoader.parse(boot),
            statePaths = statePaths,
            log = {},
            topologyDigest = TopologyLoader.sha256Hex(boot.toByteArray()),
            topologyPath = file,
        )
        daemon.start()
        try {
            awaitListening(controlPort, headPort)
            fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
            suspend fun health() = json(client.get("http://127.0.0.1:$controlPort/health").bodyAsText())
            suspend fun launched(): Long {
                val r = client.post("http://127.0.0.1:$controlPort/launch/chat") {
                    header("Authorization", "Bearer $key")
                }
                assertEquals(200, r.status.value, r.bodyAsText())
                return json(r.bodyAsText())["env"]!!.jsonObject["CLAUDE_CODE_MAX_CONTEXT_TOKENS"]!!
                    .jsonPrimitive.content.toLong()
            }
            suspend fun modelsPage(): Long {
                val r = client.get("http://127.0.0.1:$controlPort/api/models") {
                    header("Authorization", "Bearer $key")
                }
                assertEquals(200, r.status.value, r.bodyAsText())
                val head = json(r.bodyAsText())["heads"]!!.jsonArray.single().jsonObject
                return head["models"]!!.jsonArray.single().jsonObject["context_window"]!!.jsonPrimitive.long
            }
            assertEquals(131_072, launched())
            val door = Door(statePaths, key)
            assertEquals(DoorWindows(131_072, 131_072, 131_072), door.windows())

            val edited = toml(245_760)
            Files.writeString(file, edited)
            Files.setLastModifiedTime(file, FileTime.fromMillis(2_000))

            val editedDigest = TopologyLoader.sha256Hex(edited.toByteArray())
            assertEquals(editedDigest, health()["topologyDigest"]!!.jsonPrimitive.content)
            assertFalse(health()["topologyStale"]!!.jsonPrimitive.boolean)
            // The head's next session holds the edited window, the one its turns name to the gateway.
            assertEquals(245_760, launched())
            assertEquals(245_760, modelsPage())
            door.awaitWindow(245_760)

            Files.writeString(file, toml(245_760, port = headPort + 1))
            Files.setLastModifiedTime(file, FileTime.fromMillis(3_000))
            assertTrue(health()["topologyStale"]!!.jsonPrimitive.boolean)
            assertEquals(editedDigest, health()["topologyDigest"]!!.jsonPrimitive.content)
        } finally {
            daemon.stop()
            client.close()
        }
    }

    @Test
    fun `a context_window edit reaches the door of a splice toml with no heads`() = runBlocking {
        Files.writeString(tmp.resolve("key.json"), """{"api_key":"chat-key"}""")
        val file = tmp.resolve("splice.toml")
        val boot = provider(131_072)
        Files.writeString(file, boot)
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        val key = MgmtKey(statePaths).get()
        desktopOn(statePaths)
        val daemon = Daemon(
            topology = TopologyLoader.parse(boot),
            statePaths = statePaths,
            log = {},
            topologyDigest = TopologyLoader.sha256Hex(boot.toByteArray()),
            topologyPath = file,
        )
        daemon.start()
        try {
            awaitListening(controlPort)
            val door = Door(statePaths, key)
            assertEquals(DoorWindows(131_072, 131_072, 131_072), door.windows())

            Files.writeString(file, provider(245_760))
            Files.setLastModifiedTime(file, FileTime.fromMillis(2_000))
            val health = Json.parseToJsonElement(client.get("http://127.0.0.1:$controlPort/health").bodyAsText())
            assertFalse(health.jsonObject["topologyStale"]!!.jsonPrimitive.boolean, "a window edit restarts nothing")
            door.awaitWindow(245_760)
        } finally {
            daemon.stop()
            client.close()
        }
    }

    @Test
    fun `a window a local runtime starts serving reaches the door`() = runBlocking {
        val runtime = Runtime()
        Files.writeString(tmp.resolve("key.json"), """{"api_key":"local-key"}""")
        val boot = """
            [daemon]
            control_port = $controlPort

            [providers.chat]
            dialect = "openai-chat"
            base_url = "${runtime.baseUrl}"
            auth = { kind = "api-key", file = '${tmp.resolve("key.json")}' }
            pinned_model = "@first"
            local = true
            discovery = { local = true }

            [heads.chat]
            provider = "chat"
            port = $headPort
            discovery_prefix = "claude-chat--"
            pinned_model = "@first"
            claude = { command = "claude-chat", config_dir = '${tmp.resolve(".claude-chat")}' }
        """.trimIndent()
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        desktopOn(statePaths)
        val daemon = Daemon(topology = TopologyLoader.parse(boot), statePaths = statePaths, log = {})
        daemon.start()
        try {
            awaitListening(controlPort, headPort)
            val door = Door(statePaths, MgmtKey(statePaths).get())
            assertEquals(DoorWindows(8_192, 8_192, 8_192), door.windows())
            // The runtime reloads its model with a bigger context: the daemon's watch of it notices on its own beat.
            runtime.window = 32_768
            door.awaitWindow(32_768)
        } finally {
            daemon.stop()
            client.close()
            runtime.stop()
        }
    }

    // Claude Desktop's own app mode is the caller that reads the rich discovery rows, and the door is open to it.
    private fun desktopOn(paths: StatePaths) {
        Files.createDirectories(paths.stateDir)
        Files.writeString(paths.desktopFile, """{"on":true}""")
    }

    /** An Ollama runtime on loopback whose one model, `boreal`, is loaded with [window] tokens of context. */
    private class Runtime {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        @Volatile
        var window = 8_192L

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

    /** What the door says of chat's one model: the published catalog `/api/models` serves, model-catalog.json, and
     *  Claude Desktop's discovery. */
    private inner class Door(private val paths: StatePaths, private val mgmt: String) {
        private val desktop = DesktopKey(paths.desktopKeyFile) {}.get()

        suspend fun windows(): DoorWindows {
            val api = client.get("http://127.0.0.1:$controlPort/api/models") { header("Authorization", "Bearer $mgmt") }
            assertEquals(200, api.status.value, api.bodyAsText())
            val listed = client.get("http://127.0.0.1:$controlPort/desktop/v1/models") {
                header("Authorization", "Bearer $desktop")
            }
            assertEquals(200, listed.status.value, listed.bodyAsText())
            return DoorWindows(
                published = window(parsed(api.bodyAsText()), "contextWindow"),
                file = window(parsed(Files.readString(paths.modelCatalogFile)), "contextWindow"),
                discovery = listedWindow(listed.bodyAsText()),
            )
        }

        /** Waits, a few seconds at most, for every surface to carry [expected]: the catalog is published again off
         *  the read that noticed the edit. */
        suspend fun awaitWindow(expected: Long) {
            val all = DoorWindows(expected, expected, expected)
            var seen: DoorWindows? = null
            withTimeoutOrNull(WAIT_MS) {
                while (windows().also { seen = it } != all) delay(POLL_MS)
            } ?: fail<Unit>("the door never carried $expected within ${WAIT_MS}ms; last $seen")
        }

        private fun parsed(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        private fun window(body: JsonObject, field: String): Long =
            body["models"]!!.jsonArray.single().jsonObject[field]!!.jsonPrimitive.long

        /** The window the one row of a model list states, read as discovery reads a list (ListedRows,
         *  ListedWindows). */
        private fun listedWindow(body: String): Long =
            checkNotNull(ListedRows.of(Json.parseToJsonElement(body))?.single()?.let(ListedWindows::context)) { body }
    }
}

/** The window each surface of the door carries for one model. */
private data class DoorWindows(val published: Long, val file: Long, val discovery: Long)

// How long the door may take to publish a moved window again (a local runtime's is noticed on the watch's own 5 s
// beat), and how often the test looks.
private const val WAIT_MS = 20_000L
private const val POLL_MS = 50L

private const val OK = 200
private const val NOT_FOUND = 404
