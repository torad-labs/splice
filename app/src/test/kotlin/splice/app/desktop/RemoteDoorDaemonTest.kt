// desktop-remote-door (docs/specs/door-network.md, decision 6), end to end on a daemon over a fixture home, with a
// stand-in for another machine's door: `on --door` puts Claude (Splice) on it through this machine's relay, with that
// door's models and no key in the library; the relay sends that machine `splice-lan` and never this machine's desktop
// key; a door that does not answer, or `--replace-default`, is refused with nothing changed; and `on` without a door
// puts Claude (Splice) back on this machine's own.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.desktop.record.DesktopKey
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.lifecycle.seatd.RuntimeFixture
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/** Another machine's door, as a machine on a build that still shares serves it: what a launch there starts on, its
 *  models, and turns, each turn's credential headers kept for the test to read. It also stands in for this machine's
 *  own provider, which lists one model at `/v1/models`. */
private class OtherMachineDoor {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val address get() = "http://127.0.0.1:${server.address.port}"

    /** Each turn's Authorization and x-api-key, as the door got them ("-" for none), and the path it was asked. */
    val turns = ConcurrentLinkedQueue<Triple<String, String, String>>()

    init {
        server.executor = pool
        answer("/door/launch", """{"machine":"devbox","window":200000,"model":"kimi-k3","rows":[]}""")
        answer(
            "/door/v1/models",
            """{"data":[""" +
                """{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5","anthropic_family_tier":"opus",""" +
                """"is_family_default":true,"max_input_tokens":200000},""" +
                """{"id":"kimi-k3","display_name":"Kimi K3","max_effort_level":"max","max_input_tokens":256000}""" +
                """],"has_more":false}""",
        )
        answer("/v1/models", """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}]}""")
        server.createContext("/door/v1/messages") { ex ->
            val _ = ex.requestBody.readBytes()
            val auth = ex.requestHeaders.getFirst("Authorization") ?: "-"
            val apiKey = ex.requestHeaders.getFirst("x-api-key") ?: "-"
            turns += Triple(auth, apiKey, ex.requestURI.toString())
            reply(ex, """{"id":"msg_1","type":"message","role":"assistant","content":[]}""")
        }
        server.start()
    }

    private fun answer(path: String, body: String) = server.createContext(path) { ex ->
        val _ = ex.requestBody.readBytes()
        reply(ex, body)
    }

    private fun reply(ex: com.sun.net.httpserver.HttpExchange, text: String) {
        val body = text.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

class RemoteDoorDaemonTest {
    private val client = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()
    private val headPort = TestPorts.reserve()

    @Test
    fun `on --door puts Claude (Splice) on another machine's door through a relay that sends that machine no key`(
        @TempDir tmp: Path,
    ) {
        val other = OtherMachineDoor()
        try {
            withDaemon(tmp, other.address) { statePaths, mgmt, besideLib ->
                val answer = post(mgmt, """{"door":"${other.address}"}""")
                assertEquals(200, answer.status.value, answer.bodyAsText())
                val said = json.parseToJsonElement(answer.bodyAsText()).jsonObject
                assertTrue(said.str("said").contains("devbox's door at ${other.address}/door"), said.toString())
                assertEquals("kimi-k3 (the model devbox's sessions start on)", said.str("default_from"))
                val written = besideConfig(besideLib)
                val relay = "http://127.0.0.1:$controlPort/remote-door"
                assertEquals(relay, written.str("inferenceGatewayBaseUrl"))
                assertEquals("true", written.str("modelDiscoveryEnabled"))
                val models = written.getValue("inferenceModels").jsonArray.map { it.jsonObject }
                assertEquals(listOf("kimi-k3", "claude-opus-5-5"), models.map { it.str("name") })
                assertEquals("max", models[0].str("maxEffort"))
                assertEquals("claude-opus-5-5", models[0].str("behavesAs"))
                assertEquals("opus", models[1].str("anthropicFamilyTier"))
                val desktopKey = DesktopKey(statePaths.desktopKeyFile) {}.get()
                Files.list(besideLib).use { files ->
                    files.forEach { assertFalse(desktopKey in Files.readString(it), "$it") }
                }
                val state = get(mgmt)
                assertEquals("side_by_side", state.str("mode"))
                val remote = state.getValue("remote_door").jsonObject
                assertEquals("${other.address}/door", remote.str("url"))
                assertEquals("devbox", remote.str("machine"))
                assertTrue(state.str("mode_said").contains("devbox's door at ${other.address}/door"))
                relayed(other, desktopKey)
                backOnOwnDoor(mgmt, besideLib, desktopKey)
            }
        } finally {
            other.stop()
        }
    }

    @Test
    fun `a door that does not answer, an address that names none, or --replace-default changes nothing`(
        @TempDir tmp: Path,
    ) {
        val other = OtherMachineDoor()
        val silent = "http://127.0.0.1:${TestPorts.reserve()}"
        try {
            withDaemon(tmp, other.address) { _, mgmt, besideLib ->
                val bodies = listOf(
                    """{"door":"$silent"}""" to 502,
                    """{"door":"${other.address}/claude"}""" to 400,
                    """{"replace_default":true,"door":"${other.address}"}""" to 400,
                )
                for ((body, status) in bodies) {
                    val answer = post(mgmt, body)
                    assertEquals(status, answer.status.value, answer.bodyAsText())
                    assertFalse(Files.exists(besideLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")), body)
                    val state = get(mgmt)
                    assertEquals("off", state.str("mode"), body)
                    assertEquals(JsonNull, state["remote_door"], body)
                }
            }
        } finally {
            other.stop()
        }
    }

    /** Claude (Splice)'s requests at the relay: refused without the desktop key, sent on with `splice-lan` in its
     *  place with it, by the bearer or by x-api-key, at the same path under the other machine's door. */
    private suspend fun relayed(other: OtherMachineDoor, desktopKey: String) {
        val turn = """{"model":"kimi-k3","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}"""
        val url = "http://127.0.0.1:$controlPort/remote-door/v1/messages?beta=true"
        val unkeyed = client.post(url) { setBody(turn) }
        assertEquals(400, unkeyed.status.value, unkeyed.bodyAsText())
        assertTrue(other.turns.isEmpty(), "nothing reaches the other machine without the key")
        for (path in listOf("messages", "messages/count_tokens")) {
            val pinned = client.post("http://127.0.0.1:$controlPort/remote-door/v1/$path") {
                header("x-api-key", desktopKey)
                header("X-Torad-Requested-Model-SHA256", "a".repeat(64))
                setBody(turn)
            }
            assertEquals(400, pinned.status.value, pinned.bodyAsText())
            assertTrue("named weights" in pinned.bodyAsText(), pinned.bodyAsText())
        }
        assertTrue(other.turns.isEmpty(), "a call that names its weights never goes to the other machine")
        val bearer = client.post(url) {
            header("Authorization", "Bearer $desktopKey")
            header("x-splice-desktop", "app")
            setBody(turn)
        }
        assertEquals(200, bearer.status.value, bearer.bodyAsText())
        val apiKey = client.post(url) {
            header("x-api-key", desktopKey)
            setBody(turn)
        }
        assertEquals(200, apiKey.status.value, apiKey.bodyAsText())
        val expected = Triple("Bearer splice-lan", "-", "/door/v1/messages?beta=true")
        assertEquals(listOf(expected, expected), other.turns.toList())
    }

    /** `on` without --door: Claude (Splice) is back on this machine's own door, and no other machine is recorded. */
    private suspend fun backOnOwnDoor(mgmt: String, besideLib: Path, desktopKey: String) {
        val answer = post(mgmt, """{}""")
        assertEquals(200, answer.status.value, answer.bodyAsText())
        assertEquals("http://127.0.0.1:$controlPort/door", besideConfig(besideLib).str("inferenceGatewayBaseUrl"))
        val state = get(mgmt)
        assertEquals(JsonNull, state["remote_door"])
        assertEquals("side_by_side", state.str("mode"))
        val relay = client.get("http://127.0.0.1:$controlPort/remote-door/v1/models") {
            header("x-api-key", desktopKey)
        }
        assertEquals(400, relay.status.value, relay.bodyAsText())
        assertTrue(relay.bodyAsText().contains("this machine's own door"), "the relay sends nothing on now")
    }

    private fun besideConfig(besideLib: Path): JsonObject =
        json.parseToJsonElement(Files.readString(besideLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json"))).jsonObject

    private fun withDaemon(tmp: Path, providerBase: String, block: suspend (StatePaths, String, Path) -> Unit) {
        val home = Files.createDirectories(tmp.resolve("home"))
        RuntimeFixture.install(home)
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        // Electron ignores XDG_CONFIG_HOME on macOS, so Claude (Splice)'s library is where Desktop keeps it there.
        val mac = System.getProperty("os.name").startsWith("Mac")
        val root = if (mac) home.resolve("Library/Application Support") else xdg
        val besideLib = root.resolve("claude-splice/Claude-3p/configLibrary")
        val provider = tmp.resolve("anthropic.json").also { Files.writeString(it, """{"api_key":"sk-fixture"}""") }
        try {
            UserHome.within(home) {
                DesktopFixtures.within(tmp.resolve("etc/managed-settings.json")) {
                    runBlocking {
                        val statePaths = StatePaths(baseOverride = tmp.resolve("state"), envReader = { fixture[it] })
                        val mgmt = MgmtKey(statePaths).get()
                        val daemon = Daemon(
                            topology = TopologyLoader.parse(
                                anthropicHeadToml(controlPort, headPort, providerBase, provider),
                            ),
                            statePaths = statePaths,
                            log = {},
                            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                        )
                        daemon.start()
                        try {
                            awaitListening(controlPort, headPort)
                            block(statePaths, mgmt, besideLib)
                        } finally {
                            daemon.stop()
                        }
                    }
                }
            }
        } finally {
            client.close()
        }
    }

    private suspend fun post(mgmt: String, body: String): HttpResponse =
        client.post("http://127.0.0.1:$controlPort/api/desktop/on") {
            header("Authorization", "Bearer $mgmt")
            setBody(body)
        }

    private suspend fun get(mgmt: String): JsonObject {
        val response = client.get("http://127.0.0.1:$controlPort/api/desktop") {
            header("Authorization", "Bearer $mgmt")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}
