// An operator's change of one person whose caller goes away just after it reached the disk (docs/specs/server-mode.md,
// F3): it is in force all the same, and the next change of somebody else does not undo it.
package splice.server.profile

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

internal class PersonChangeLeftBehindTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()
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

    @AfterEach
    fun stop() {
        rig.close()
        head.stop(0)
    }

    private fun turn(key: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/claude-team/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .POST(HttpRequest.BodyPublishers.ofString("""{"model":"m","messages":[]}"""))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** Where a caller runs that is cancelled as it is about to go on after [file] first names [person]. */
    private class LeavesOnceWritten(private val file: Path, private val person: String) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (Files.exists(file) && person in Files.readString(file)) context.cancel()
            Dispatchers.IO.dispatch(context, block)
        }
    }

    @Test
    fun `a cap written just before its caller left holds, also after the next person is changed`() {
        val mode = rig.open(state, listOf(StandInHead(head.address.port)))
        runBlocking {
            val caller = LeavesOnceWritten(state.resolve("server").resolve("people.json"), "ada@team.example")
            val left = launch(caller) {
                mode.personApi.set("ada@team.example", buildJsonObject { put("rpm", 1) })
            }
            left.join()
            assertTrue(left.isCancelled, "the caller was still there when its change was answered")
            mode.personApi.set("bob@team.example", buildJsonObject { put("rpm", 5) })
        }

        val ada = rig.keyFor("ada@team.example")
        assertEquals(200, turn(ada).statusCode())
        val second = turn(ada)
        assertEquals(429, second.statusCode(), second.body())
        assertTrue("rpm_per_person = 1" in second.body(), second.body())
    }
}
