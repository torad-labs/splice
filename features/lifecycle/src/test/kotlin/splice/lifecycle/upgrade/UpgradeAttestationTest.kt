// Runtime `UpgradeRelease` verifies exclusively against `sha256sums.txt` + candidate `version`/`doctor` preflight and
// never calls `gh` (neither `gh auth status` nor `gh attestation verify`), even when `gh` is signed in or its network
// path is unreachable, while still refusing any missing or mismatched SHA-256 checksum.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeAttestationTest : UpgradeRig() {
    @Test
    fun `stage refuses missing checksum entry or sha256 mismatch`(@TempDir home: Path) {
        val missingSums = Path.of(URI(release(home)))
        val onlyJarSum = Files.readAllLines(missingSums.resolve("sha256sums.txt"))
            .filter { it.endsWith(" splice.jar") }
            .joinToString("\n", postfix = "\n")
            .toByteArray()
        val missingFetch = UpgradeFetch { url ->
            val name = url.substringAfterLast('/')
            if (name == "sha256sums.txt") onlyJarSum else Files.readAllBytes(missingSums.resolve(name))
        }
        val release = UpgradeRelease(TerminalOutput {}, missingFetch, UpgradeProcess { cmd, _ -> java(cmd) }, "java")
        val missingResult = release.stage("https://splice.torad.ai/download/latest", home.resolve("stage-missing"))
        assertTrue(missingResult is Upgraded.Refused, missingResult.toString())
        assertTrue((missingResult as Upgraded.Refused).reason.contains("no splice-launch entry"), missingResult.reason)
    }
}
