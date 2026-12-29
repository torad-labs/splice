// NEW: Dec 29, 2026: the session tools ask `seatd` for the seats first, which takes a while. What the caller may reach,
// and which seat a peer has, is read after that: a caller revoked or narrowed meanwhile acts on nothing, and a peer
// that moved is stopped where it is now.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import java.nio.file.Path

private const val OUTSIDE = "the target is outside this peer's sendTo"

class SeatToolScopeTest {
    @Test
    fun `a caller whose sendTo was narrowed while the seats were listed reaches no seat outside it`(
        @TempDir dir: Path,
    ) {
        for (tool in listOf("read_peer_session", "stop_peer_session", "resume_peer_session")) {
            lateinit var rig: PeerSelfRig
            val seatd = RigSeatd(listOf("seat-a"), mapOf("list" to Meanwhile { rig.caller(listOf("seat-z")) }))
            rig = PeerSelfRig(dir.resolve(tool), RigOutside(seatd = seatd))
            testApplication {
                rig.caller()
                application { routing { rig.mount(this) } }

                val answer = rig.tool(client, rig.key("caller"), tool, """{"to":"seat-a"}""")

                assertEquals(OUTSIDE, JsonScalars.str(answer, "error"), "$tool: $answer")
                assertEquals(emptyList<String>(), seatd.ran.toList(), tool)
            }
        }
    }

    @Test
    fun `a caller revoked while the seats were listed acts on none`(@TempDir dir: Path) = testApplication {
        lateinit var rig: PeerSelfRig
        val seatd = RigSeatd(listOf("seat-a"), mapOf("list" to Meanwhile { rig.store.revoke("caller") }))
        rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
        rig.caller()
        application { routing { rig.mount(this) } }

        val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"seat-a"}""")

        assertEquals("unauthorized", JsonScalars.str(answer, "error"), "$answer")
        assertEquals(emptyList<String>(), seatd.ran.toList())
    }

    @Test
    fun `a peer that moved to another seat while the seats were listed is stopped there`(@TempDir dir: Path) =
        testApplication {
            lateinit var rig: PeerSelfRig
            val moving = Meanwhile { rig.peer("worker", seat = "seat-b") }
            val seatd = RigSeatd(listOf("seat-a", "seat-b"), mapOf("list" to moving))
            rig = PeerSelfRig(dir, RigOutside(seatd = seatd))
            rig.caller()
            rig.peer("worker", seat = "seat-a")
            application { routing { rig.mount(this) } }

            val answer = rig.tool(client, rig.key("caller"), "stop_peer_session", """{"to":"worker"}""")

            assertEquals("seat-b", JsonScalars.str(answer, "stopped"), "$answer")
            assertEquals(listOf("stop seat-b"), seatd.ran.toList())
        }
}
