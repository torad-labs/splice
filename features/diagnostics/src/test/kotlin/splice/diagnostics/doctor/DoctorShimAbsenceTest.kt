// DR-69 absence-class arms for doctor's install probes: an UNREADABLE wrapper/shim used to
// diagnose as "not linked"/"missing" — telling the operator to reinstall through a chmod. Only
// proven absence is missing; indeterminate access is its own FAIL naming the real remedy, and
// installedShimVersion THROWS on it instead of reading as "no marker".
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.launch.install.InstallShim
import splice.storage.config.RunningJar
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DoctorShimAbsenceTest {

    private fun shareEnv(tmp: Path) = EnvReader { name ->
        mapOf(
            "SPLICE_SHARE_DIR" to tmp.resolve("share").toString(),
            "SPLICE_BIN_DIR" to tmp.resolve("bin").toString(),
        )[name]
    }

    private fun installProbes(jar: RunningJar = DoctorTestPorts.noJar) =
        DoctorInstallProbes(DoctorTestPorts.probes(), jar)

    private fun <T> withDenied(dir: Path, block: () -> T): T = try {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"))
        block()
    } finally {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
    }

    @Test
    fun `an unreadable wrapper diagnoses as access, not as not-linked`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        Files.writeString(bin.resolve("claudex"), "#!/bin/sh\n")
        val check = withDenied(bin) {
            DoctorPathCheck(DoctorTestPorts.probes()).wrapperCheck(bin.resolve("claudex"), "claudex")
        }
        assertTrue(check.toString().contains("unreadable"), check.toString())
        assertTrue(check.toString().contains("not missing"), check.toString())

        val closed = Files.createDirectories(tmp.resolve("closed"))
        Files.writeString(closed.resolve("splice-launch"), "#!/bin/sh\n")
        val link = Files.createSymbolicLink(bin.resolve("splice"), closed.resolve("splice-launch"))
        val behind = withDenied(closed) { DoctorPathCheck(DoctorTestPorts.probes()).wrapperCheck(link, "splice") }
        assertEquals(CheckStatus.FAIL, behind.status)
        assertTrue("unreadable" in behind.detail && "dangling" !in behind.detail, behind.detail)
        assertNull(behind.fixId, "linking again cannot open a closed folder")
    }

    @Test
    fun `an unreadable shim throws from installedShimVersion and warns UNREADABLE`(@TempDir tmp: Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.writeString(share.resolve("splice-launch"), "const SPLICE_SHIM_VERSION = \"9.9.9\";\n")
        val env = shareEnv(tmp)
        withDenied(share) {
            assertThrows(IOException::class.java) { InstallShim().installedShimVersion(env) }
            val warning = InstallShim().shimStalenessWarning(env)
            assertTrue(warning != null && warning.contains("UNREADABLE"), warning ?: "<null>")
        }
    }

    @Test
    fun `a missing launcher has a plain finding and remedy with paths and instructions in detail`(@TempDir tmp: Path) {
        val shim = installProbes().installationChecks(DoctorTopology.Absent, shareEnv(tmp))
            .single { it.name == "shim" }
        assertEquals(CheckStatus.FAIL, shim.status)
        assertEquals("splice's launcher is missing", shim.detail.substringBefore(". "))
        assertEquals("reinstall splice's launcher", shim.fix)
        assertEquals(FixKind.ADVICE, shim.fixKind)
        assertTrue(shim.detail.contains(tmp.resolve("share/splice-launch").toString()), shim.detail)
        assertTrue(shim.detail.contains("./install.sh"), shim.detail)
        assertTrue(shim.detail.contains("release installer"), shim.detail)
    }

    @Test
    fun `a stale launcher uses the same plain remedy and keeps installation instructions in detail`(
        @TempDir tmp: Path,
    ) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.writeString(share.resolve("splice-launch"), "const SPLICE_SHIM_VERSION = \"0.0.0\";\n")
        val shim = installProbes().installationChecks(DoctorTopology.Absent, shareEnv(tmp))
            .single { it.name == "shim" }
        assertEquals(CheckStatus.WARN, shim.status)
        assertEquals("reinstall splice's launcher", shim.fix)
        assertEquals(FixKind.ADVICE, shim.fixKind)
        assertTrue(shim.detail.contains("./install.sh"), shim.detail)
        assertTrue(shim.detail.contains("release installer"), shim.detail)
    }

    @Test
    fun `a genuinely absent shim is null marker and no warning`(@TempDir tmp: Path) {
        val env = shareEnv(tmp)
        assertNull(InstallShim().installedShimVersion(env))
        assertEquals(null, InstallShim().shimStalenessWarning(env))
    }

    @Test
    fun `doctor's shim check classifies denied access as unreadable, not missing`(@TempDir tmp: Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.writeString(share.resolve("splice-launch"), "const SPLICE_SHIM_VERSION = \"9.9.9\";\n")
        Files.createDirectories(tmp.resolve("bin"))
        val checks = withDenied(share) {
            installProbes().installationChecks(DoctorTopology.Absent, shareEnv(tmp))
        }
        val shim = checks.single { it.toString().contains("launch shim") }
        assertTrue(shim.toString().contains("unreadable"), shim.toString())
        assertTrue(shim.toString().contains("not missing"), shim.toString())
    }

    // DR-85 (batches 6+7 review): a DANGLING shim is neither missing nor an access problem — it
    // needs exactly the reinstall the unreadable branch forbids. MgmtKey/DoctorPathCheck already
    // carry the three-way idiom; these pin it onto the shim surfaces.
    @Test
    fun `doctor's shim check names a dangling shim and the reinstall remedy`(@TempDir tmp: Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.createSymbolicLink(share.resolve("splice-launch"), share.resolve("gone-target"))
        Files.createDirectories(tmp.resolve("bin"))
        val checks = installProbes().installationChecks(DoctorTopology.Absent, shareEnv(tmp))
        val shim = checks.single { it.toString().contains("launch shim") }
        assertTrue(shim.toString().contains("dangling"), shim.toString())
        assertTrue(shim.toString().contains("install.sh"), shim.toString())
    }

    @Test
    fun `a dangling shim staleness warning names dangling, not access`(@TempDir tmp: Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.createSymbolicLink(share.resolve("splice-launch"), share.resolve("gone-target"))
        val warning = InstallShim().shimStalenessWarning(shareEnv(tmp))
        assertTrue(warning != null && warning.contains("dangling"), warning ?: "<null>")
    }

    // DR-86 (batches 6+7 review): jarCheck is a REPORTER — DR-70's "return the path and let the
    // consumer fail" is right for the spawn consumer, but doctor rendering OK for a jar it cannot
    // stat inverts DR-69's own contract. The row must name the third state.
    @Test
    fun `doctor's jar check names an unreadable jar instead of OK`(@TempDir tmp: Path) {
        val spliceShare = Files.createDirectories(
            tmp.resolve("home").resolve(".local").resolve("share").resolve("splice"),
        )
        val installed = Files.writeString(spliceShare.resolve("splice.jar"), "jar-bytes")
        Files.createDirectories(tmp.resolve("share"))
        Files.createDirectories(tmp.resolve("bin"))
        // The jar's path arrives through RunningJar (app's AdminSupport.selfJar in production).
        val checks = withDenied(spliceShare) {
            installProbes(RunningJar { installed }).installationChecks(DoctorTopology.Absent, shareEnv(tmp))
        }
        val jar = checks.single { it.name == "jar" }
        assertEquals(CheckStatus.FAIL, jar.status)
        assertTrue("unreadable" in jar.detail, jar.detail)

        Files.delete(installed)
        val gone = installProbes(RunningJar { installed }).installationChecks(DoctorTopology.Absent, shareEnv(tmp))
            .single { it.name == "jar" }
        assertEquals(CheckStatus.FAIL, gone.status)
        assertTrue("is missing" in gone.detail && "unreadable" !in gone.detail, gone.detail)
    }
}
