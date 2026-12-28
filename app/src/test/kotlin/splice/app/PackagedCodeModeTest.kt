// The shipped fat JAR must carry code mode's pinned native host, not the legacy GraalJS runtime. codeModePackagedTest
// hands it this jar; a normal :app:test skips these arms (the legacy reference suite covers the Graal worker).
package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val PACKAGED_JAR_PROPERTY = "codeMode.packagedJar"
private const val PROBE_SECONDS = 120L

class PackagedCodeModeTest {
    @Test
    fun `the shipped jar extracts and runs code mode on its bundled native host`(@TempDir home: Path) {
        val jar = packagedJar()
        val testClasses =
            File(PackagedNativeProbe::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val log = home.resolve("probe.log").toFile()
        val process = ProcessBuilder(
            java,
            "-Duser.home=$home",
            "-cp",
            "$jar${File.pathSeparator}$testClasses",
            PackagedNativeProbe::class.java.name,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            val finished = process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            val output = log.readText()
            assertTrue(finished, "packaged native probe did not finish:\n$output")
            assertEquals(0, process.exitValue(), output)
            assertTrue(output.lineSequence().any { it.trim() == "42" }, output)
        } finally {
            process.destroyForcibly()
        }
    }

    private fun packagedJar(): Path {
        val path = System.getProperty(PACKAGED_JAR_PROPERTY)?.let(Path::of)
        assumeTrue(path != null && Files.isRegularFile(path), "runs under :app:codeModePackagedTest")
        return checkNotNull(path)
    }
}
