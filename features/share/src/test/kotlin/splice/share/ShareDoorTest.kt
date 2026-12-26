// The door on the share listener (docs/specs/door-network.md): what another machine's `claude` reads to launch, and the
// turns it posts, over real HTTP against a listener on loopback. What a person sees: a launch that names the machine, its
// models and its window; a turn that reaches the door; a daemon with no door that says so.
package splice.share

import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.testing.TestPorts
import splice.core.topology.ShareConfig
import splice.share.server.DOOR_STARTING
import splice.share.server.ShareDoor
import splice.share.server.ShareListener
import splice.share.server.SharedDoorLaunch
import splice.share.server.SharedDoorRow
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

internal class ShareDoorTest {
    private val sharePort = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private var listener: ShareListener? = null

    private val launch = SharedDoorLaunch(
        machine = "devbox",
        window = 500_000,
        model = "gpt-6-astra",
        rows = listOf(
            SharedDoorRow("gpt-6-astra", "GPT-6 Astra", "claudex"),
            SharedDoorRow("kimi-k3", "Kimi K3", "kimi"),
        ),
    )

    private val door = object : ShareDoor {
        var ready = true
        override suspend fun launch(): SharedDoorLaunch? = launch.takeIf { ready }

        override suspend fun answer(call: ApplicationCall, counting: Boolean) {
            call.respondText(if (counting) "counted" else "answered")
        }

        override suspend fun models(call: ApplicationCall) {
            call.respondText("{\"data\":[]}")
        }
    }

    private fun listening(withDoor: Boolean) {
        listener = ShareListener(
            ShareConfig(enabled = true, port = sharePort),
            machine = "devbox",
            io = Dispatchers.IO,
            log = {},
            door = door.takeIf { withDoor },
        ).also { it.start() }
    }

    @AfterEach
    fun stop() {
        listener?.stop()
    }

    private fun send(path: String, post: Boolean = false, type: String = "application/json"): Pair<Int, String> {
        val uri = URI.create("http://127.0.0.1:$sharePort$path")
        val builder = HttpRequest.newBuilder(uri).header("Content-Type", type)
        val body = HttpRequest.BodyPublishers.ofString("{}")
        val request = (if (post) builder.POST(body) else builder.GET()).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    /** [path] asked with [method] and no body: what a method the door neither reads nor posts with is answered. */
    private fun ask(method: String, path: String): Int {
        val uri = URI.create("http://127.0.0.1:$sharePort$path")
        val request = HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.noBody()).build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
    }

    @Test
    fun `another machine reads the models, window and machine its claude launches with`() {
        listening(withDoor = true)
        val (status, body) = send("/door/launch")
        assertEquals(200, status)
        val read = Json.decodeFromString(SharedDoorLaunch.serializer(), body)
        assertEquals(launch, read)
    }

    @Test
    fun `another machine reads the door's models from its v1 models`() {
        listening(withDoor = true)
        assertEquals(200 to "{\"data\":[]}", send("/door/v1/models"))
        assertEquals(404, send("/door/v1/models", post = true).first)
    }

    @Test
    fun `the launch and the models are read with GET alone, as a team's door reads its models`() {
        listening(withDoor = true)
        val others = listOf("PUT" to "/door/v1/models", "DELETE" to "/door/v1/models", "PATCH" to "/door/launch")
        for ((method, path) in others) assertEquals(404, ask(method, path), "$method $path")
    }

    @Test
    fun `a turn and a count posted to the door reach it`() {
        listening(withDoor = true)
        assertEquals(200 to "answered", send("/door/v1/messages?beta=true", post = true))
        assertEquals(200 to "counted", send("/door/v1/messages/count_tokens", post = true))
    }

    @Test
    fun `a turn that is not JSON is refused before the door sees it`() {
        listening(withDoor = true)
        val (status, body) = send("/door/v1/messages", post = true, type = "text/plain")
        assertEquals(400, status)
        assertTrue(body.contains("must be application/json"), body)
    }

    @Test
    fun `a door whose heads are still starting says when it opens`() {
        door.ready = false
        listening(withDoor = true)
        val (status, body) = send("/door/launch")
        assertEquals(503, status)
        assertTrue(body.contains(DOOR_STARTING), body)
    }

    @Test
    fun `a daemon with no door says devbox runs none`() {
        listening(withDoor = false)
        val (status, body) = send("/door/launch")
        assertEquals(404, status)
        assertTrue(body.contains("devbox runs no door"), body)
    }

    @Test
    fun `an unknown path under the door is a 404 in the machine's name`() {
        listening(withDoor = true)
        assertEquals(404, send("/door/v1/other", post = true).first)
    }
}
