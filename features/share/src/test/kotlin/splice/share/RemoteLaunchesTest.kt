// The context window a command another machine serves launches Claude Code with (docs/specs/server-mode.md, F7): the
// one the server declares for the model it pins, or the one this laptop pinned for the command in its place.
package splice.share

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudePolicy
import splice.core.server.SharedLaunch
import splice.core.server.SharedModels
import splice.core.server.SharedSignIn
import splice.core.topology.RemoteConfig
import splice.launch.HeadTrees
import splice.launch.LaunchSpec
import splice.launch.RemoteLaunch
import splice.share.client.RemoteLaunches
import splice.share.client.RemoteTrees
import splice.share.server.ServerLogins
import splice.share.server.ServerSignedIn
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.Executor

class RemoteLaunchesTest {
    @TempDir lateinit var home: Path

    /** Whether the box refuses this laptop's key, as after it was revoked. */
    @Volatile private var refusing = false

    /** A team's box serving `claude-team` on one model with a 200k window. */
    private val box = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val models = SharedModels("big", listOf("big"), mapOf("big" to "Big"), SERVER_WINDOW, JsonArray(listOf()))
            val launch = SharedLaunch("gpu-box", "claude-team", "team", models, TIMEOUT_MS, SharedSignIn("", "Team"))
            val body = Json.encodeToString(SharedLaunch.serializer(), launch).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (refusing) 401 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        executor = Executor { Thread.startVirtualThread(it) }
        start()
    }
    private val address = "http://127.0.0.1:${box.address.port}/claude-team"

    @AfterEach
    fun stop() = box.stop(0)

    /** What `claude-team` launches with, linked as [remote]. */
    private fun launched(remote: RemoteConfig): LaunchSpec {
        val trees = RemoteTrees { HeadTrees(home.resolve(".claude-$it")) }
        val policy = ClaudePolicy(emptySet(), emptySet())
        val launches = RemoteLaunches(mapOf("claude-team" to remote), trees, policy, Dispatchers.IO)
        val ready = assertInstanceOf(RemoteLaunch.Ready::class.java, runBlocking { launches.launch("claude-team") })
        return ready.spec
    }

    @Test
    fun `commands launched at once each keep the launch their server answered`() = runBlocking {
        val server = "http://127.0.0.1:${box.address.port}"
        val folder = home.resolve("logins")
        ServerLogins(folder).signedIn(server, "laptop", ServerSignedIn("dana", "synthetic-key", "syn", null))
        val commands = (1..PARALLEL).map { "claude-$it" }
        val trees = RemoteTrees { HeadTrees(home.resolve(".claude-$it")) }

        // As a process of its own launches it: with nothing shared but the folder.
        suspend fun started(command: String): RemoteLaunch? = RemoteLaunches(
            mapOf(command to RemoteConfig("$server/$command")),
            trees,
            ClaudePolicy(emptySet(), emptySet()),
            Dispatchers.IO,
            ServerLogins(folder),
        ).launch(command)

        commands.map { async(Dispatchers.IO) { started(it) } }.awaitAll()
        refusing = true

        val lost = commands.filter { started(it) !is RemoteLaunch.Ready }
        assertEquals(emptyList<String>(), lost, "with no key left, each starts from the launch it kept")
    }

    private fun window(remote: RemoteConfig): Long = launched(remote).models.contextWindow

    @Test
    fun `a linked command launches with the window its server declares`() {
        assertEquals(SERVER_WINDOW, window(RemoteConfig(address)))
    }

    @Test
    fun `a window the laptop pinned takes the server's place`() {
        assertEquals(64_000L, window(RemoteConfig(address, window = 64_000L)))
    }
}

// Enough launches at once that two of them write the record in the same moment.
private const val PARALLEL = 40
private const val SERVER_WINDOW = 200_000L
private const val TIMEOUT_MS = 600_000L
