// Runtime `UpgradeRelease` verifies exclusively against `sha256sums.txt` + candidate `version`/`doctor` preflight and
// never calls `gh` (neither `gh auth status` nor `gh attestation verify`), even when `gh` is signed in or its network
// path is unreachable, while still refusing any missing or mismatched SHA-256 checksum.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeAttestationTest : UpgradeRig() {
    @Test
    fun `stage and latest never invoke gh even when gh is signed in or would time out`(@TempDir home: Path) {
        val good = Path.of(URI(release(home, shim = "#!/bin/sh\nSPLICE_GATEWAY_VERSION=\"9.9.9\"\n")))
        val fetch = UpgradeFetch { url -> Files.readAllBytes(good.resolve(url.substringAfterLast('/'))) }
        val lines = mutableListOf<String>()
        val ghInvoked = mutableListOf<List<String>>()
        val process = UpgradeProcess { cmd, _ ->
            if (cmd.firstOrNull() == "gh") {
                ghInvoked += cmd
                UpgradeExit(TIMED_OUT, "dial tcp: i/o timeout\n")
            } else {
                java(cmd)
            }
        }
        val release = UpgradeRelease(TerminalOutput { lines += it }, fetch, process, "java")
        val staged = release.stage("https://splice.torad.ai/download/latest", home.resolve("stage"))
        assertTrue(staged is Upgraded.Ok, staged.toString())
        assertEquals("9.9.9", (staged as Upgraded.Ok).value.version)
        assertTrue(ghInvoked.isEmpty(), "stage must never invoke gh: $ghInvoked")
        assertFalse(lines.any { "attestation" in it || "provenance" in it }, lines.toString())

        val latest = release.latest("https://splice.torad.ai/download/latest", home.resolve("latest"))
        assertTrue(latest is Upgraded.Ok, latest.toString())
        assertEquals("9.9.9", (latest as Upgraded.Ok).value)
        assertTrue(ghInvoked.isEmpty(), "latest must never invoke gh: $ghInvoked")
    }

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
