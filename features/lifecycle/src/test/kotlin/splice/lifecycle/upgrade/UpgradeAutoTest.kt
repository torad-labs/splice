// The daemon's updater reads the release site from the environment it was given, as the rest of the upgrade does.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class UpgradeAutoTest {

    /** RED before: the updater's channel read the process environment, so a daemon given another release site
     *  (SPLICE_RELEASE_URL) still asked the public one, and installed what that one listed. */
    @Test
    fun `a look starts the newest release of the site the daemon was given`(@TempDir home: Path) {
        val share = Files.createDirectories(home.resolve("share"))
        Files.writeString(share.resolve("managed-install"), "install.sh\n")
        val launched = mutableListOf<List<String>>()
        LocalReleaseSite("""[{"draft":false,"prerelease":false,"tag_name":"v99.0.0"}]""").use { site ->
            val env = EnvReader { name ->
                when (name) {
                    "SPLICE_SHARE_DIR" -> share.toString()
                    "SPLICE_RELEASE_URL" -> site.url
                    "HOME" -> home.toString()
                    else -> null
                }
            }
            val runs = UpgradeRuns(env) { _, args ->
                launched += args
                null
            }
            UpgradeAuto(env, runs, { AutoUpdatePolicy(enabled = true, beta = false) }) { }.look()
        }
        assertEquals(listOf(listOf("upgrade", "--to", "v99.0.0", "--auto")), launched)
    }
}
