// Verify that `splice doctor`'s prerequisite probes never report or invoke `gh` at runtime, even when an executable
// `gh` is present on PATH (runtime install, upgrade, and doctor make zero calls to gh or GitHub APIs).
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DoctorAuthProbeFailureTest {
    @Test
    fun `prerequisiteChecks never probes or reports gh even when gh is on PATH`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val ghCalled = tmp.resolve("gh-called")
        val gh = bin.resolve("gh")
        Files.writeString(gh, "#!/bin/sh\ntouch \"$ghCalled\"\nexit 0\n")
        Files.setPosixFilePermissions(gh, PosixFilePermissions.fromString("rwxr-xr-x"))
        for (tool in listOf("curl", "claude")) {
            val stub = bin.resolve(tool)
            Files.writeString(stub, "#!/bin/sh\necho \"$tool 1.0.0\"\nexit 0\n")
            Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val pathEnv = EnvReader { name -> if (name == "PATH") bin.toString() else null }
        val checks = DoctorProbes(DoctorTestPorts.noJar).prerequisiteChecks(pathEnv)
        assertFalse(checks.any { it.name == "gh" }, "doctor must not report a gh prerequisite: $checks")
        assertFalse(Files.exists(ghCalled), "doctor must never execute gh at runtime")
    }
}
