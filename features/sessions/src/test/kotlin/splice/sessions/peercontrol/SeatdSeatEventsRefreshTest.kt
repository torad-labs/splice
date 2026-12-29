// The daemon's one view of the seats starts empty and is filled by one `seatd list`. Until that list is laid over it
// the view says nothing, so a look at the peers waits for the list, however many look at once and whatever became of the
// look that asked for it: an empty view read as "no seat runs" would revoke every peer that stands for a seat.
//
// The list is a real program that ends when the test lets it: it reads its answer from a FIFO, whose opening for write
// returns once the program reads it.
package splice.sessions.peercontrol

import io.ktor.client.HttpClient
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

// The longest the stand-in's programs are waited for.
private const val WAIT_MS = 30_000L
private const val SEATS =
    """{"ok":true,"command":"list","result":{"seats":[{"seat":"$WORKER_SEAT","pid":9001,"exited":false}]}}"""

class SeatdSeatEventsRefreshTest {
    @Test
    fun `a look at the peers while seatd still lists waits for the list, and revokes no peer`(@TempDir tmp: Path) =
        followed(tmp) { rig, looks ->
            val first = async { rig.listed(client) }
            val list = listing(rig)
            withTimeout(WAIT_MS) { looks.receive() }
            val second = async { rig.listed(client) }
            withTimeout(WAIT_MS) { looks.receive() }

            withContext(Dispatchers.IO) { list.use { it.write("$SEATS\n".toByteArray()) } }

            assertEquals(listOf(WORKER), second.await())
            assertEquals(listOf(WORKER), first.await())
            assertNotNull(rig.store.get(WORKER))
        }

    @Test
    fun `a look that ended before seatd listed leaves the next one to list again`(@TempDir tmp: Path) =
        followed(tmp) { rig, _ ->
            val first = launch { checkNotNull(rig.events).liveSeatNames() }
            val list = listing(rig)
            first.cancelAndJoin()
            withContext(Dispatchers.IO) { list.close() }
            rig.answers("list", "echo '$SEATS'")

            assertEquals(listOf(WORKER), rig.listed(client))
            assertNotNull(rig.store.get(WORKER))
        }

    /** Runs [test] with the subscription held and nothing listed yet. Each look tells its channel once it has read the
     *  seats or waits for them. */
    private fun followed(
        tmp: Path,
        test: suspend Followed.(rig: SeatdRig, looks: Channel<Unit>) -> Unit,
    ) = testApplication {
        val rig = SeatdRig(tmp)
        rig.worker()
        ProcessBuilder("mkfifo", rig.file("seats").toString()).inheritIO().start().waitFor()
        rig.answers("list", "exec cat seats")
        rig.answers("subscribe", """echo '{"ok":true,"command":"subscribe","result":{"subscribed":true}}'; exec cat""")
        val held = CompletableDeferred<Unit>()
        val events = SeatdSeatEvents(
            SeatdPeerBridge(rig.runner),
            ProcessSeatdSubscribe(rig.env),
            LogSink { held.complete(Unit) },
        )
        rig.events = events
        val looks = Channel<Unit>(Channel.UNLIMITED)
        application {
            routing {
                get("/api/peers") {
                    coroutineScope {
                        // off IO, where the call runs: there `seatd list` would run in place, with no return before it ends
                        val look = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { rig.manage.list(call) }
                        looks.send(Unit)
                        look.join()
                    }
                }
            }
        }
        coroutineScope {
            val following = launch { events.run() }
            withTimeout(WAIT_MS) { held.await() }
            Followed(this@testApplication, this).test(rig, looks)
            following.cancelAndJoin()
        }
    }

    private class Followed(application: ApplicationTestBuilder, scope: CoroutineScope) : CoroutineScope by scope {
        val client: HttpClient = application.client
    }

    /** Returns once `seatd list` runs: its answer, to be written. */
    private suspend fun listing(rig: SeatdRig): OutputStream =
        withContext(Dispatchers.IO) { Files.newOutputStream(rig.file("seats")) }
}
