// The daemon's subscription to seatd's events, over a real program: every seat that ends is told to who follows the
// ends, however slow he is, and a program that answers the subscription with something else, and never exits, is ended
// and asked again.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

// The longest the stand-in's programs are waited for.
private const val WAIT_MS = 30_000L
private const val ACCEPTED = """echo '{"ok":true,"command":"subscribe","result":{"subscribed":true}}'"""

// One exit in the slow reader's hands and 64 waiting for him: the next one finds no room.
private const val NO_ROOM_AT = 66
private const val LAST = "seat-last"

class SeatdSubscriptionTest {
    private val following = CompletableDeferred<Unit>()

    private fun subscription(rig: SeatdRig) = SeatdSeatEvents(
        SeatdPeerBridge(rig.runner),
        ProcessSeatdSubscribe(rig.env),
        LogSink { if ("following seat events" in it) following.complete(Unit) },
        waiter = Waiter { },
    )

    @Test
    fun `every seat that ends is told, past what waits for a slow reader`(@TempDir tmp: Path) = runBlocking {
        val rig = SeatdRig(tmp)
        val fifo = rig.file("events")
        ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor()
        rig.answers("subscribe", "$ACCEPTED; exec cat events")
        val events = subscription(rig)
        val run = launch { events.run() }
        withTimeout(WAIT_MS) {
            following.await()
            assertEquals(listOf(WORKER_SEAT), events.seats()?.map { it.seat })
            val ends = (1..100).map { "seat-$it" }
            val slow = CompletableDeferred<Unit>()
            val told = async(start = CoroutineStart.UNDISPATCHED) {
                events.exits.onEach { seat ->
                    if (seat == ends.first()) {
                        while (events.seats().orEmpty().none { it.seat == "seat-$NO_ROOM_AT" }) yield()
                        slow.complete(Unit)
                    }
                }.takeWhile { it != LAST }.toList()
            }

            withContext(Dispatchers.IO) { Files.newBufferedWriter(fifo) }.use { seatd ->
                ends.forEach { seatd.write(exit(it)) }
                seatd.flush()
                slow.await()
                seatd.write(exit(LAST))
                seatd.flush()
                assertEquals(ends, told.await())
            }
        }
        run.cancelAndJoin()
    }

    @Test
    fun `a program that answers with something else and stays is ended, and seatd is asked again`(@TempDir tmp: Path) =
        testApplication {
            val rig = SeatdRig(tmp)
            application { routing { rig.mount(this) } }
            rig.worker()
            rig.answers(
                "subscribe",
                """
                if [ -e asked ]; then $ACCEPTED; exec cat; fi
                touch asked
                echo '{"event":"activity","seat":"$WORKER_SEAT"}'
                exec tail -f /dev/null
                """.trimIndent(),
            )
            val events = subscription(rig)
            rig.events = events
            coroutineScope {
                val run = launch { events.run() }
                assertNotNull(withTimeoutOrNull(WAIT_MS) { following.await() }, "seatd was never asked again")
                assertEquals(setOf(WORKER_SEAT), events.liveSeatNames())
                assertEquals(listOf(WORKER), rig.listed(client))
                run.cancelAndJoin()
            }
        }

    private fun exit(seat: String) = "{\"event\":\"exit\",\"seat\":\"$seat\",\"group\":null,\"pid\":9001}\n"
}
