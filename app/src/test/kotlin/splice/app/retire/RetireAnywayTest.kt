package splice.app.retire

// head-catalog (gw-retire): what stands in the way of retiring or restoring a head is said with the choice that goes
// ahead anyway, and taking that choice loses nothing: a running session keeps running, and changed files are kept.
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.io.path.writeText

private const val SESSION = "5f0c2f0e-0000-4000-8000-000000000001"
private const val NAMED = """"heads":["${RetirementRig.COMMAND}"]"""
private const val SHIPPED = """{"env":{"X":"1"}}"""
private const val MINE = """{"mine":true}"""

class RetireAnywayTest {
    @Test
    fun `a head a live session runs on is retired only when asked to go ahead`(@TempDir root: Path) = testApplication {
        val rig = RetirementRig(root, liveSessions = listOf(SESSION))
        val settings = rig.folder.resolve("settings.json").apply { writeText(SHIPPED) }
        application { routing { rig.mount.register(this) } }

        val refused = rig.ask(client, "retire", "{$NAMED}")

        assertFalse(refused.ok, "${refused.said}")
        assertTrue(refused.said.single().contains(SESSION), "the session is named: ${refused.said}")
        assertTrue(refused.said.single().contains("splice claude retire ${RetirementRig.COMMAND} --anyway"))
        assertEquals(SHIPPED, settings.readText())

        val done = rig.ask(client, "retire", """{$NAMED,"anyway":true}""")

        assertTrue(done.ok, "${done.said}")
        assertFalse(Files.exists(settings))
        assertTrue(done.said.any { SESSION in it }, "the session left running is named: ${done.said}")
        assertTrue(done.said.any { RetirementRig.MODEL in it }, "its provider's models are named: ${done.said}")
    }

    @Test
    fun `a file changed since retiring is written over only when asked, and is kept`(@TempDir root: Path) =
        testApplication {
            val rig = RetirementRig(root)
            val settings = rig.folder.resolve("settings.json").apply { writeText(SHIPPED) }
            application { routing { rig.mount.register(this) } }
            assertTrue(rig.ask(client, "retire", "{$NAMED}").ok)
            settings.writeText(MINE)

            val refused = rig.ask(client, "restore", "{$NAMED}")

            assertFalse(refused.ok, "${refused.said}")
            assertTrue(refused.said.any { settings.toString() in it }, "the file is named: ${refused.said}")
            assertTrue(refused.said.any { "splice claude restore ${RetirementRig.COMMAND} --anyway" in it })
            assertEquals(MINE, settings.readText())

            val done = rig.ask(client, "restore", """{$NAMED,"anyway":true}""")

            assertTrue(done.ok, "${done.said}")
            assertEquals(SHIPPED, settings.readText())
            assertEquals(1, rig.backups.walk().count { it.readText() == MINE }, "the changed file is kept")
        }
}
