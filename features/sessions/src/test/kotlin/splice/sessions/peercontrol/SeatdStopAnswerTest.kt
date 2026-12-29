// stop_peer_session revokes the peer of the seat it stopped, so it takes only seatd's own word that the seat stopped:
// exit 0 with `"ok": true`, as the CLI prints and exits on every success. What the result then holds is seatd's to say.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import java.nio.file.Path

private const val STOP = "stop_peer_session"
private const val STOP_WORKER = """{"to":"$WORKER_SEAT"}"""
private const val UNREADABLE = "seatd's answer could not be read"

class SeatdStopAnswerTest {
    @Test
    fun `a stop seatd did not report as done leaves the peer registered and says why`(@TempDir tmp: Path) =
        testApplication {
            val rig = SeatdRig(tmp)
            application { routing { rig.mount(this) } }
            rig.worker()
            val bearer = rig.caller()

            val answers = mapOf(
                """echo '{"ok":true,"command":"stop","result":{}}'; exit 4""" to "seatd exited with code 4",
                """echo '{"ok":"true","command":"stop","result":{"killed":true}}'""" to UNREADABLE,
                """echo '{"ok":true,"command":"stop","result":"killed"}'""" to UNREADABLE,
            )
            answers.forEach { (script, why) ->
                rig.answers("stop", script)
                val reply = rig.tool(client, bearer, STOP, STOP_WORKER)
                assertNotNull(rig.store.get(WORKER), "revoked on $script")
                assertEquals("unavailable", JsonScalars.str(reply, "status"), reply.toString())
                assertEquals(why, JsonScalars.str(reply, "reason"))
            }
        }

    @Test
    fun `a stop seatd reports as done retires the peer, whatever its result says of the kill`(@TempDir tmp: Path) =
        testApplication {
            val rig = SeatdRig(tmp)
            application { routing { rig.mount(this) } }
            val bearer = rig.caller()

            val results = listOf(
                ""","result":{"killed":true}""",
                ""","result":{"killed":true,"confirmed":false}""",
                ""","result":{"killed":false}""",
                "",
            )
            results.forEach { result ->
                rig.worker()
                rig.answers("stop", """echo '{"ok":true,"command":"stop"$result}'""")
                val reply = rig.tool(client, bearer, STOP, STOP_WORKER)
                assertEquals(WORKER_SEAT, JsonScalars.str(reply, "stopped"), reply.toString())
                assertEquals(WORKER, JsonScalars.str(reply, "retired"), reply.toString())
                assertNull(rig.store.get(WORKER))
            }
        }
}
