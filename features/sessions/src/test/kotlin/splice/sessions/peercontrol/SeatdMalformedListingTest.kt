// A peer that stands for a seat is revoked once `seatd list` no longer names the seat. An answer that does not
// say which seats run names nothing, so it revokes no one: only a whole list without the seat does.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SeatdMalformedListingTest {
    @Test
    fun `a listing that does not say which seats run revokes no peer`(@TempDir tmp: Path) = testApplication {
        val rig = SeatdRig(tmp)
        application { routing { rig.mount(this) } }
        rig.worker()

        val malformed = listOf(
            """{}""",
            """[]""",
            """{"seats":{"$WORKER_SEAT":{"pid":9001,"exited":false}}}""",
            """{"seats":["$WORKER_SEAT"]}""",
            """{"seats":[{"seat":"other-seat","pid":9002,"exited":false},{"pid":9001,"exited":false}]}""",
            """{"seats":[{"seat":7,"pid":9001,"exited":false}]}""",
        )
        malformed.forEach { result ->
            rig.lists(result)
            assertEquals(listOf(WORKER), rig.listed(client), result)
            assertNotNull(rig.store.get(WORKER), "revoked on $result")
        }
    }

    @Test
    fun `an empty listing says that no seat runs, and the peer of a gone seat is revoked`(@TempDir tmp: Path) =
        testApplication {
            val rig = SeatdRig(tmp)
            application { routing { rig.mount(this) } }
            rig.worker()
            assertEquals(listOf(WORKER), rig.listed(client), "its seat runs")

            rig.lists("""{"seats":[]}""")

            assertEquals(emptyList<String>(), rig.listed(client))
            assertNull(rig.store.get(WORKER))
        }
}
