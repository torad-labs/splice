package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

internal class DoorPoolAvailabilityTest {
    @Test
    fun `both doors wait for first pool evidence then serve and later refuse a removed model`(@TempDir dir: Path) =
        runTest {
            withContext(Dispatchers.Default) {
                val dispatches = AtomicInteger()
                val requested = CountDownLatch(1)
                val publish = CountDownLatch(1)
                val pending = ChatBoxServer("pending", onChat = { dispatches.incrementAndGet() }, onModels = {
                    requested.countDown()
                    check(publish.await(12, TimeUnit.SECONDS))
                    """{"data":[{"id":"team-model"}]}"""
                })
                val replacement = ChatBoxServer("replacement", onChat = { dispatches.incrementAndGet() }, onModels = {
                    """{"data":[{"id":"new-model"}]}"""
                })
                val alternate = ChatBoxServer("alternate", onChat = { dispatches.incrementAndGet() })
                val server = DynamicUpstreamsServer(dir, headless = true, alternateBase = alternate.baseUrl)
                try {
                    server.writeUpstreams("[]")
                    server.start()
                    val denied = server.keyAllowedOn("restricted@example.com", "other")
                    server.writeUpstreams(member(pending))
                    assertTrue(requested.await(10, TimeUnit.SECONDS))
                    assertStatuses(server, "team-model", 503)
                    val hidden = server.teamDoorTurn("team-model", denied)
                    assertStatus("denied team key", hidden, 400)
                    assertTrue("is not served here" in hidden.body(), hidden.body())
                    assertEquals(0, dispatches.get(), "refused requests never reach any member")

                    publish.countDown()
                    awaitModel(server, "team-model")
                    assertStatuses(server, "team-model", 200)

                    server.writeUpstreams(member(replacement))
                    awaitModel(server, "new-model")
                    assertStatuses(server, "team-model", 400)
                    assertEquals(2, dispatches.get(), "only the two served requests can reach a member")
                } finally {
                    publish.countDown()
                    server.close()
                    pending.stop()
                    replacement.stop()
                    alternate.stop()
                }
            }
        }

    private suspend fun awaitModel(server: DynamicUpstreamsServer, model: String) = withTimeout(10_000) {
        while (server.openAiModels(model).statusCode() != 200) delay(50.milliseconds)
    }

    private fun member(box: ChatBoxServer) = """[{"name":"gpu","url":"${box.baseUrl}"}]"""

    private fun assertStatuses(server: DynamicUpstreamsServer, requested: String, expected: Int) {
        assertAll(
            { assertStatus("local door", server.doorTurn(requested), expected) },
            { assertStatus("team door", server.turn("/door/v1/messages", model = "claude-box--$requested"), expected) },
        )
    }

    private fun assertStatus(door: String, response: HttpResponse<String>, expected: Int) {
        assertEquals(expected, response.statusCode(), "$door: ${response.body()}")
    }
}
