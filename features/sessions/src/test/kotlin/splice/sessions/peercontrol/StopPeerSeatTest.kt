// NEW: Dec 29, 2026: stop_peer_session retires the peer of the seat it stopped. `seatd stop` takes a while, and a
// peer that took the name for another seat in the meantime is not the one stopped: it stays, and so does its helper.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import java.nio.file.Path

private const val SEATED = "worker"
private const val HELPER = "/run/x/worker.sock"

class StopPeerSeatTest {
    @Test
    fun `a peer registered anew for another seat while the seat stops is not retired`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            var replacement = ""
            val seatd = RigSeatd(
                listOf("seat-a", "seat-b"),
                mapOf(
                    "stop" to Meanwhile {
                        rig.store.revoke(SEATED)
                        replacement = rig.peer(SEATED, seat = "seat-b")
                    },
                ),
            )
            rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            rig.peer(SEATED, seat = "seat-a")
            rig.helpers.sockets[SEATED] = HELPER
            application { routing { rig.mount(this) } }

            val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"$SEATED"}""")

            assertEquals("seat-a", JsonScalars.str(answer, "stopped"), "$answer")
            assertFalse("retired" in answer, "$answer")
            assertEquals(replacement, rig.store.get(SEATED)?.sessionId)
            assertEquals(HELPER, rig.helpers.running(SEATED)?.socket, "the new peer's helper still runs")
        }

    @Test
    fun `a peer that moved to another seat while its old one stops is not retired`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            val moving = Meanwhile { rig.peer(SEATED, seat = "seat-b") }
            val seatd = RigSeatd(listOf("seat-a", "seat-b"), mapOf("stop" to moving))
            rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            val session = rig.peer(SEATED, seat = "seat-a")
            application { routing { rig.mount(this) } }

            val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"$SEATED"}""")

            assertEquals("seat-a", JsonScalars.str(answer, "stopped"), "$answer")
            assertFalse("retired" in answer, "$answer")
            assertEquals(session, rig.store.get(SEATED)?.sessionId)
        }

    @Test
    fun `a peer that moved while the seats were listed is retired only with the seat it has now`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            val moving = Meanwhile { rig.peer(SEATED, seat = "seat-b") }
            val seatd = RigSeatd(listOf("seat-a", "seat-b"), mapOf("list" to moving))
            rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            rig.peer(SEATED, seat = "seat-a")
            application { routing { rig.mount(this) } }

            val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"$SEATED"}""")

            assertEquals(SEATED, JsonScalars.str(answer, "retired"), "$answer")
            assertEquals("seat-b", JsonScalars.str(answer, "stopped"), "the retired peer's own seat: $answer")
        }

    @Test
    fun `the peer of the stopped seat is retired, also when its key was rotated meanwhile`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            val seatd = RigSeatd(listOf("seat-a"), mapOf("stop" to Meanwhile { rig.store.rotate(SEATED) }))
            rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            rig.peer(SEATED, seat = "seat-a")
            rig.helpers.sockets[SEATED] = HELPER
            application { routing { rig.mount(this) } }

            val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"$SEATED"}""")

            assertEquals(SEATED, JsonScalars.str(answer, "retired"), "$answer")
            assertNull(rig.store.get(SEATED))
            assertNull(rig.helpers.running(SEATED))
        }
}
