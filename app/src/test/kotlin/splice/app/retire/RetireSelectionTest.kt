package splice.app.retire

// head-catalog (gw-retire): the retire and restore routes act on the heads a body names or on every one, never on a
// guess. A body that says neither, or both, or says it in another type, changes nothing and is told what to send.
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

private const val NAMED = """"heads":["${RetirementRig.COMMAND}"]"""

class RetireSelectionTest {
    @Test
    fun `a body that names no clear choice of heads retires and restores none`(@TempDir root: Path) = testApplication {
        val rig = RetirementRig(root)
        val settings = rig.folder.resolve("settings.json")
        settings.writeText("{}")
        application { routing { rig.mount.register(this) } }
        val unclear = listOf(
            "{}",
            "not json",
            """{"heads":[]}""",
            """{"heads":"${RetirementRig.COMMAND}"}""",
            """{"heads":["${RetirementRig.COMMAND}",7]}""",
            """{"all":"true"}""",
            """{"all":false}""",
            """{$NAMED,"all":true}""",
            """{$NAMED,"all":"true"}""",
        )

        for (body in unclear) {
            for (act in listOf("retire", "restore")) {
                val answer = rig.ask(client, act, body)

                assertEquals(HttpStatusCode.OK, answer.status, "$act $body")
                assertFalse(answer.ok, "$act $body: ${answer.said}")
                assertTrue(answer.said.single().contains("\"all\": true"), "$act $body: ${answer.said}")
                assertTrue(Files.exists(settings), "$act $body left the head as it was")
            }
        }
    }

    @Test
    fun `all alone retires every head and restores it`(@TempDir root: Path) = testApplication {
        val rig = RetirementRig(root)
        val settings = rig.folder.resolve("settings.json")
        settings.writeText("{}")
        application { routing { rig.mount.register(this) } }

        assertTrue(rig.ask(client, "retire", """{"all":true}""").ok)
        assertFalse(Files.exists(settings))
        assertTrue(rig.ask(client, "restore", """{"all":true}""").ok)
        assertTrue(Files.exists(settings))
    }
}
