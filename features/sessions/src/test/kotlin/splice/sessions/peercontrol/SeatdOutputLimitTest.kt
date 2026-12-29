// What a seatd command prints is held whole in the daemon's memory, so it is read up to a limit far above any answer
// seatd gives. A command that prints more is ended, and the caller is told that, not handed a part of the answer.
package splice.sessions.peercontrol

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import java.nio.file.Path

private const val NINE_MIB = "head -c 9437184 /dev/zero | tr '\\0' a"
private const val TOO_MUCH = "seatd printed more than 8 MiB"

class SeatdOutputLimitTest {
    @Test
    fun `a capture past the limit is answered as too long, never in part or whole`(@TempDir tmp: Path) =
        testApplication {
            val rig = SeatdRig(tmp)
            application { routing { rig.mount(this) } }
            val bearer = rig.caller()
            rig.answers("status", """echo '{"ok":true,"command":"status","result":{"seat":"$WORKER_SEAT"}}'""")
            rig.answers(
                "capture",
                """printf '{"ok":true,"command":"capture","result":{"text":"'; $NINE_MIB; echo '"}}'""",
            )

            val arguments = """{"to":"$WORKER_SEAT","capture":true}"""
            val reply = rig.tool(client, bearer, "read_peer_session", arguments)

            assertEquals(setOf("to", "coordination", "seat", "status", "captureError"), reply.keys)
            assertEquals(TOO_MUCH, JsonScalars.str(reply, "captureError"))
        }

    @Test
    fun `a stop that floods its error output is answered as too long`(@TempDir tmp: Path) = testApplication {
        val rig = SeatdRig(tmp)
        application { routing { rig.mount(this) } }
        val bearer = rig.caller()
        rig.answers("stop", "$NINE_MIB >&2; exit 4")

        val reply = rig.tool(client, bearer, "stop_peer_session", """{"to":"$WORKER_SEAT"}""")

        assertEquals(TOO_MUCH, JsonScalars.str(reply, "reason").orEmpty().take(TOO_MUCH.length + 1))
    }
}
