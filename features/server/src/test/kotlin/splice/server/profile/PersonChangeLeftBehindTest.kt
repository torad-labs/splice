// An operator's change of one person whose caller goes away just after it reached the disk (docs/specs/server-mode.md,
// F3): it is in force all the same, and the next change of somebody else does not undo it. The test takes the change
// one step at a time, so the caller leaves at that moment and no other.
package splice.server.profile

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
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
import splice.core.topology.ServerConfig
import splice.core.util.LogSink
import splice.server.StandInHead
import splice.server.routes.ServerAnswer
import splice.share.relay.AuthenticatedRelay
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

internal class PersonChangeLeftBehindTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val port = TestPorts.reserve()
    private val head = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { exchange ->
            exchange.use {
                exchange.requestBody.readAllBytes()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.write("{}".encodeToByteArray())
            }
        }
        start()
    }

    /** Where the server's blocking work runs, a file's write among it. */
    private val disk = Steps()
    private var opened: ServerMode? = null

    @AfterEach
    fun stop() {
        disk.stepping = false
        runBlocking { opened?.close() }
        head.stop(0)
    }

    /** Runs what it is given at once, or while [stepping] only as the test takes each step. */
    private class Steps : CoroutineDispatcher() {
        private val waiting = LinkedBlockingQueue<Runnable>()

        @Volatile
        var stepping = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (stepping) waiting += block else Dispatchers.IO.dispatch(context, block)
        }

        fun next(what: String): Runnable =
            checkNotNull(waiting.poll(WITHIN_S, TimeUnit.SECONDS)) { "never came to: $what" }
    }

    private fun serve(): ServerMode {
        val machine = object : SharedHeads {
            override val machine: String = "gpu-box"

            override fun offered(): List<SharedHead> = listOf(StandInHead(head.address.port))
        }
        val config = ServerConfig(listen = "127.0.0.1:$port", commands = listOf("claude-team"))
        val key = TurnKey(MgmtKey(StatePaths(baseOverride = state)))
        val reach = ServerReach(ServerRelay(AuthenticatedRelay(key)::open))
        val mode = ServerMode(config, Files.createDirectories(state.resolve("server")), disk, LogSink {})
        opened = mode
        mode.open(ServerAddress("127.0.0.1", port), machine, reach, state)
        return mode
    }

    private fun turn(key: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/claude-team/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .POST(HttpRequest.BodyPublishers.ofString("""{"model":"m","messages":[]}"""))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `a cap written just before its caller left holds, also after the next person is changed`() {
        val mode = serve()
        val key = runBlocking {
            val minted = mode.keyApi.create(buildJsonObject { put("person", "ada@team.example") })
            assertInstanceOf(ServerAnswer.Done::class.java, minted).body.getValue("key").jsonPrimitive.content
        }
        val people = state.resolve("server").resolve("people.json")
        runBlocking {
            val caller = Steps().apply { stepping = true }
            disk.stepping = true
            val change = launch(caller) {
                mode.personApi.set("ada@team.example", buildJsonObject { put("rpm", 1) })
            }
            caller.next("the change starts").run()
            disk.next("the change is written").run()
            assertTrue("ada@team.example" in Files.readString(people), "the change is not on the disk")
            val goesOn = caller.next("the caller goes on")
            change.cancel()
            goesOn.run()
            change.join()
            disk.stepping = false
            mode.personApi.set("bob@team.example", buildJsonObject { put("rpm", 5) })
        }

        assertEquals(200, turn(key).statusCode())
        val second = turn(key)
        assertEquals(429, second.statusCode(), "ada's cap was lost; ${Files.readString(people)}")
        assertTrue("rpm_per_person = 1" in second.body(), second.body())
    }
}

// Each step comes at once; nothing waits this long unless the test is failing.
private const val WITHIN_S = 20L
