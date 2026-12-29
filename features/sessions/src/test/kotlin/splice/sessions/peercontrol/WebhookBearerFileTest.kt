// NEW: Dec 29, 2026: PUT /api/peers/{name}/webhook with a bearerFile that is no bearer file: a path no file can have, a
// pipe, and a file whose size says nothing of what it holds. Each is refused in words and sets no webhook.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class WebhookBearerFileTest {
    private fun refused(dir: Path, bearerFile: String, why: String) = testApplication {
        val rig = PeerSelfRig(dir)
        rig.peer("gary")
        application { routing { rig.mount(this) } }

        val answer = rig.setWebhook(client, "gary", """{"url":"https://example.com/hook","bearerFile":"$bearerFile"}""")

        assertEquals(HttpStatusCode.BadRequest, answer.status, "${answer.body}")
        assertEquals(why, answer.error)
        assertNull(rig.store.get("gary")?.webhook)
    }

    @Test
    fun `a path that holds a NUL is refused as no absolute path`(@TempDir dir: Path) =
        refused(dir, "/etc/hook\\u0000bearer", "bearerFile must be an absolute path")

    @Test
    fun `a pipe is refused, whatever is written to it`(@TempDir dir: Path) {
        val pipe = dir.resolve("pipe")
        assertEquals(0, ProcessBuilder("mkfifo", "$pipe").start().waitFor())
        val writer = ProcessBuilder("/bin/sh", "-c", "echo token > '$pipe'").start()
        try {
            refused(dir, "$pipe", "the bearer file is missing or not a regular file")
        } finally {
            writer.destroyForcibly().waitFor()
        }
    }

    /** The kernel's files are regular and say they are empty, as a file that grows after it was measured does. */
    @Test
    fun `a file that holds more than its size says is refused as too large`(@TempDir dir: Path) {
        val file = Path.of("/proc/self/smaps")
        assumeTrue(Files.isRegularFile(file))
        refused(dir, "$file", "the bearer file is empty or too large")
    }

    @Test
    fun `an empty file is refused, and a token is kept without its line end`(@TempDir dir: Path) {
        refused(dir.resolve("a"), "${Files.createFile(dir.resolve("empty"))}", "the bearer file is empty or too large")
        val token = Files.writeString(dir.resolve("token"), "t".repeat(4_095) + "\n")
        testApplication {
            val rig = PeerSelfRig(dir.resolve("b"))
            rig.peer("gary")
            application { routing { rig.mount(this) } }

            val answer = rig.setWebhook(client, "gary", """{"url":"https://example.com/hook","bearerFile":"$token"}""")

            assertEquals(HttpStatusCode.OK, answer.status, "${answer.body}")
            assertEquals("t".repeat(4_095), Files.readString(rig.store.dir("gary").resolve("webhook.bearer")).trim())
        }
    }
}
