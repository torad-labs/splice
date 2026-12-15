// NEW: 2026-12-15 — `claude` launched on another machine's door discovers that door's models in Claude Code's gateway
// mode, at that door's address, once the door lists them; a machine from before still hands its picker's rows.
package splice.share

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudePolicy
import splice.client.desktop.GATEWAY_BASE_URL
import splice.client.desktop.GATEWAY_DISCOVERY
import splice.core.topology.RemoteConfig
import splice.launch.HeadTrees
import splice.launch.RemoteLaunch
import java.net.InetSocketAddress
import java.nio.file.Path

class RemoteDoorLaunchTest {
    @TempDir lateinit var home: Path

    private var lists = true

    /** A machine sharing its door: `claude-alpha--alpha-1` on a 200k window. */
    private val machine = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/door/launch") { exchange ->
            val launch = SharedDoorLaunch(
                "devbox",
                200_000L,
                "claude-alpha--alpha-1",
                listOf(SharedDoorRow("claude-alpha--alpha-1", "Alpha 1", "claude")),
                listsModels = lists,
            )
            val body = Json.encodeToString(SharedDoorLaunch.serializer(), launch).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    @AfterEach
    fun stop() = machine.stop(0)

    /** The `--settings` overlay `claude-devbox` launches with. */
    private fun overlay(): String {
        val remote = RemoteConfig("http://127.0.0.1:${machine.address.port}/door")
        val trees = RemoteTrees { HeadTrees(home.resolve(".claude-$it")) }
        val launches = RemoteLaunches(
            mapOf("claude-devbox" to remote),
            trees,
            ClaudePolicy(emptySet(), emptySet()),
            Dispatchers.IO,
        )
        val door = assertInstanceOf(RemoteLaunch.Door::class.java, runBlocking { launches.launch("claude-devbox") })
        return door.spec.overlay
    }

    @Test
    fun `a door that lists its models is discovered, with no picker of rows over it`() {
        lists = true
        val overlay = Json.parseToJsonElement(overlay()).jsonObject
        val env = overlay.getValue("env").jsonObject
        val door = "http://127.0.0.1:${machine.address.port}/door"
        assertEquals(door, env.getValue(GATEWAY_BASE_URL).jsonPrimitive.content, "Claude Code asks this door's list")
        assertEquals("1", env.getValue(GATEWAY_DISCOVERY).jsonPrimitive.content)
        assertFalse("modelPicker" in overlay, "Claude Code's discovery of the door is the picker")
    }

    @Test
    fun `a door from before hands its picker's rows`() {
        lists = false
        val overlay = overlay()
        assertTrue("modelPicker" in overlay && "claude-alpha--alpha-1" in overlay, overlay)
    }
}
