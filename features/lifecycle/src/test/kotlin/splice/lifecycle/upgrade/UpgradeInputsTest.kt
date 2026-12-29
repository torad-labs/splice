// What the upgrade makes of input it did not write: the release site's list, a file:// release, the installed layout and
// a release's own health report. Each arrives the way it does on a machine, over HTTP or off the disk.
package splice.lifecycle.upgrade

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val PAST_THE_LIMIT = 5 * 1024 * 1024

internal class UpgradeInputsTest : UpgradeRig() {

    private fun newest(releases: String): Upgraded<String> = LocalReleaseSite(releases).use { site ->
        ReleaseChannel(EnvReader { if (it == "SPLICE_RELEASE_URL") site.url else null }).newest(beta = true)
    }

    /** RED before: a list cut off in transit threw past the channel's own answer. */
    @Test
    fun `a releases list that is not whole is refused, not thrown`() {
        val read = newest("[") as Upgraded.Refused
        assertTrue("not JSON" in read.reason, read.reason)
    }

    /** RED before: `-1` was read as a negative number, below `2`. SemVer (11.4.3) puts an identifier with a letter or a
     *  hyphen above every numeric one. */
    @Test
    fun `a prerelease identifier with a hyphen sorts above a numeric one`() {
        val list = listOf("v1.0.0-2", "v1.0.0--1").joinToString(",", "[", "]") {
            """{"draft":false,"prerelease":true,"tag_name":"$it"}"""
        }
        assertEquals("1.0.0--1", (newest(list) as Upgraded.Ok).value)
    }

    /** RED before: a fetch held in memory took whatever a server went on sending. */
    @Test
    fun `a list far larger than any list is not read to its end`() {
        val read = newest(" ".repeat(PAST_THE_LIMIT) + "[]") as Upgraded.Refused
        assertTrue("sent more than" in read.reason, read.reason)
    }

    /** RED before: a release file that could not be opened was reported as one the release does not have. */
    @Test
    fun `a file release under a path that cannot be opened is a failure, not an absent asset`(@TempDir tmp: Path) {
        val file = Files.writeString(tmp.resolve("not-a-folder"), "")
        val site = LocalReleaseSite(files = tmp)
        site.use {
            val gone = JdkUpgradeFetch().download("${it.url}/gone", tmp.resolve("a"), "", QuietDownload())
            assertEquals(Downloaded.Absent, gone)
        }
        assertThrows(UpgradeFetchFailed::class.java) {
            JdkUpgradeFetch().download("${file.toUri()}/splice.jar", tmp.resolve("b"), "", QuietDownload())
        }
    }

    /** RED before: a report row with no status counted as a healthy one, so a broken report compared as all clear. */
    @Test
    fun `a health report with a row that says nothing is not compared`(@TempDir home: Path) {
        flatInstall(home)
        release(home)
        doctorAfter = """{"checks":[{"id":"installation/PATH"}]}"""
        val (ok, out) = LocalReleaseSite(files = home.resolve("release")).use { site ->
            captured { command(home, site.url).upgrade(listOf("--to", "v9.9.9")) }
        }
        assertTrue(ok, out)
        assertTrue("Health checks could not be compared" in out, out)
    }

    private fun status(share: Path): JsonObject {
        val status = ConsoleUpgradeStatus(EnvReader { if (it == "SPLICE_SHARE_DIR") share.toString() else null })
        lateinit var body: String
        testApplication {
            application { routing { get("/api/upgrade") { UpgradeRoute().upgradeJson(call, status::json) } } }
            body = client.get("/api/upgrade").bodyAsText()
        }
        return Json.parseToJsonElement(body).jsonObject
    }

    /** RED before: a layout that could not be read answered "no previous release" with no reason. */
    @Test
    fun `a release layout that cannot be read says so, and one with no previous release does not`(@TempDir tmp: Path) {
        val empty = status(Files.createDirectories(tmp.resolve("empty")))
        assertEquals(JsonNull, empty["rollback_target"])
        assertEquals(JsonNull, empty["rollback_unavailable_reason"])
        val broken = Files.createDirectories(tmp.resolve("broken"))
        Files.writeString(broken.resolve("releases"), "not a folder")
        val unread = status(broken)
        assertEquals(JsonNull, unread["rollback_target"])
        assertNotEquals(JsonNull, unread["rollback_unavailable_reason"])
    }
}
