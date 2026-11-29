// Cloudflare-only release attestation alignment in UpgradeRelease: missing GitHub attestations warn and continue
// on verified SHA-256 unless strict requireAttestation is set; genuine verification failures still hard-refuse.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class UpgradeAttestationTest : UpgradeRig() {
    @Test
    fun `missing GitHub attestation on Cloudflare release warns and continues on verified sha256`(
        @TempDir home: Path,
    ) {
        val good = Path.of(URI(release(home)))
        val fetch = UpgradeFetch { url -> Files.readAllBytes(good.resolve(url.substringAfterLast('/'))) }
        val lines = mutableListOf<String>()
        val process = UpgradeProcess { cmd, _ ->
            when {
                cmd.take(3) == listOf("gh", "auth", "status") -> UpgradeExit(0, "")
                cmd.take(3) == listOf("gh", "attestation", "verify") ->
                    UpgradeExit(1, "Error: no attestations found for subject sha256:abc\n")
                else -> java(cmd)
            }
        }
        val release = UpgradeRelease(TerminalOutput { lines += it }, fetch, process, "java")
        val staging = home.resolve("stage")
        val staged = release.stage("https://splice.torad.ai/download/latest", staging)
        assertTrue(staged is Upgraded.Ok, staged.toString())
        val ok = staged as Upgraded.Ok
        assertEquals("9.9.9", ok.value.version)
        assertTrue(ok.value.provenanceGap?.contains("Cloudflare-only") == true, ok.value.toString())
        assertTrue(lines.any { "no GitHub attestation published" in it }, lines.toString())
    }

    @Test
    fun `requireAttestation refuses missing GitHub attestation and forged signature always refuses`(
        @TempDir home: Path,
    ) {
        val good = Path.of(URI(release(home)))
        val fetch = UpgradeFetch { url -> Files.readAllBytes(good.resolve(url.substringAfterLast('/'))) }
        val missingProc = UpgradeProcess { cmd, _ ->
            when {
                cmd.take(3) == listOf("gh", "auth", "status") -> UpgradeExit(0, "")
                cmd.take(3) == listOf("gh", "attestation", "verify") ->
                    UpgradeExit(1, "Error: no attestations found for subject\n")
                else -> java(cmd)
            }
        }
        val strict = UpgradeRelease(TerminalOutput {}, fetch, missingProc, "java", requireAttestation = true)
        val strictResult = strict.stage("https://splice.torad.ai/download/latest", home.resolve("stage-strict"))
        assertTrue(strictResult is Upgraded.Refused, strictResult.toString())

        val forgedProc = UpgradeProcess { cmd, _ ->
            when {
                cmd.take(3) == listOf("gh", "auth", "status") -> UpgradeExit(0, "")
                cmd.take(3) == listOf("gh", "attestation", "verify") ->
                    UpgradeExit(1, "Error: signature verification failed\n")
                else -> java(cmd)
            }
        }
        val forged = UpgradeRelease(TerminalOutput {}, fetch, forgedProc, "java")
        val forgedResult = forged.stage("https://splice.torad.ai/download/latest", home.resolve("stage-forged"))
        assertTrue(forgedResult is Upgraded.Refused, forgedResult.toString())
    }
}
