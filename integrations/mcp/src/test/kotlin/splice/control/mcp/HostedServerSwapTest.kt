// What the host may do while an old child's exit is still being handled, held open here through the ChildReaped seam.
// A session that lists tools after a replacement took the process slot must get the new child's list, not the answer
// the old child gave; and no second copy of a server may start while its first is still closing.
package splice.control.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val WAIT_MS = 10_000L

class HostedServerSwapTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val old = FakeMcpServer.entry()
    private var global = JsonObject(mapOf("fake" to old))

    private val exitEntered = CountDownLatch(1)
    private val exitMayFinish = CountDownLatch(1)
    private val exits = AtomicInteger()

    /** The first child to exit is held in its exit wait until the test lets it go; later ones are reaped as usual.
     *  The first is reaped before the test is told: stdout closes a beat before the kernel reaps a dead child, and a
     *  listing in that beat would still find the old child alive and be written to it. */
    private val holdFirstExit = ChildReaped { child ->
        if (exits.getAndIncrement() == 0) {
            check(child.waitFor(WAIT_MS, TimeUnit.MILLISECONDS)) { "the old child never exited" }
            exitEntered.countDown()
            check(exitMayFinish.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the test never released the old child" }
        }
        child.waitFor(1, TimeUnit.SECONDS)
    }

    private fun registry(): HostedServers {
        val config = McpHostConfig()
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", { "K" }, DirectoryProbe { false })
        val launcher = McpProcessLauncher { spec ->
            ProcessBuilder(listOf(spec.command) + spec.args)
                .apply { environment().putAll(spec.env) }
                .start()
        }
        return HostedServers(sharing, { global }, config, launcher, JsonRpcCodec(), { }, McpSessions(config.clock))
            .apply { reaped = holdFirstExit }
    }

    private fun request(id: Int, method: String, params: String? = null): JsonObject {
        val tail = params?.let { ""","params":$it""" }.orEmpty()
        return json.parseToJsonElement("""{"jsonrpc":"2.0","id":$id,"method":"$method"$tail}""").jsonObject
    }

    private fun op(id: Int, name: String): JsonObject =
        request(id, "tools/call", """{"name":"echo","arguments":{"op":"$name"}}""")

    private suspend fun HostedServer.listing(id: Int): String {
        val reply = call("fake", "s", JsonPrimitive(id) as JsonElement, request(id, "tools/list"))
        return reply["result"]!!.jsonObject["listing"]!!.jsonPrimitive.content
    }

    @Test
    fun `a session listing tools after a replacement took the slot during the old child's exit gets the new list`() =
        runBlocking {
            val servers = registry()
            val server = (servers.acquire("fake") as McpResult.Served).value
            try {
                assertEquals("1", server.listing(1))
                server.call("fake", "s", JsonPrimitive(2), op(2, "notify"))
                assertEquals("2", server.listing(3), "the old child's second listing, now cached")

                val crashed = async(Dispatchers.Default) {
                    server.call("fake", "s", JsonPrimitive(4), op(4, "crash"))
                }
                assertTrue(exitEntered.await(WAIT_MS, TimeUnit.MILLISECONDS), "the old child's exit was reached")

                val afterSwap = withTimeout(WAIT_MS) { server.listing(5) }

                assertEquals("1", afterSwap, "the replacement's first listing, not the old child's cached second one")
                exitMayFinish.countDown()
                withTimeout(WAIT_MS) { crashed.await() }
                Unit
            } finally {
                exitMayFinish.countDown()
                servers.closeAll("test")
            }
        }

    @Test
    fun `a changed configuration keeps the old launch from starting again until its child is gone`() =
        oldLaunchStaysTaken { servers -> servers.acquire("fake") }

    @Test
    fun `a replacement keeps the old launch from starting again until its child is gone`() =
        oldLaunchStaysTaken { servers ->
            assertTrue(servers.replacements.pause("fake"))
            servers.replacements.replace("fake")
        }

    /** [move] takes `fake` to a new launch, and `alias` still asks for the one it left. */
    private fun oldLaunchStaysTaken(move: suspend (HostedServers) -> McpResult<Any>) = runBlocking {
        val servers = registry()
        try {
            val server = (servers.acquire("fake") as McpResult.Served).value
            server.listing(1)
            servers.release("fake", server)
            global = JsonObject(mapOf("fake" to FakeMcpServer.entry(mapOf("MOVED" to "1")), "alias" to old))

            val moving = async(Dispatchers.Default) { move(servers) }
            assertTrue(exitEntered.await(WAIT_MS, TimeUnit.MILLISECONDS), "the old child's exit was reached")

            assertEquals(
                McpResult.Refused("previous hosted MCP generation is still stopping"),
                servers.acquire("alias"),
            )
            exitMayFinish.countDown()
            assertTrue(withTimeout(WAIT_MS) { moving.await() } is McpResult.Served)
            assertTrue(servers.acquire("alias") is McpResult.Served, "the launch is free once its child is gone")
        } finally {
            exitMayFinish.countDown()
            servers.closeAll("test")
        }
    }
}
