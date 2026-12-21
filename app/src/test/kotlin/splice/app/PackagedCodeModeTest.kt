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
import java.util.zip.ZipFile

private const val PACKAGED_JAR_PROPERTY = "codeMode.packagedJar"
private const val PROBE_SECONDS = 120L

class PackagedCodeModeTest {

    @Test
    fun `the shipped jar carries no legacy GraalJS runtime`() {
        val jar = packagedJar()
        ZipFile(jar.toFile()).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            val graal = names.filter { name ->
                name.startsWith("org/graalvm/") || name.startsWith("com/oracle/truffle/") ||
                    name.startsWith("META-INF/resources/engine/") ||
                    name == "META-INF/services/com.oracle.truffle.api.provider.InternalResourceProvider"
            }
            assertEquals(emptyList<String>(), graal, "the production jar carries legacy GraalJS runtime entries")
            val legacy = names.filter {
                it.startsWith("splice/codemode/engine/") || it.startsWith("splice/codemode/JvmCodeMode") ||
                    it.startsWith("splice/codemode/CodeModeWorker") ||
                    it.startsWith("splice/codemode/SharedCodeModeWorker")
            }
            assertEquals(emptyList<String>(), legacy, "reference-only worker classes leaked into the release")
            val bom = entryText(zip, "META-INF/bom.cdx.json")
            val licenses = entryText(zip, "META-INF/dependency-licenses.json")
            assertTrue("org.graalvm" !in bom, "the release SBOM still names GraalJS")
            assertTrue("org.graalvm" !in licenses, "the release license inventory still names GraalJS")
            assertTrue(names.any { it.startsWith("splice/codemode/native/") && it.endsWith("/host.properties") })
            assertTrue("splice/codemode/native/platforms" in names, "the jar lacks the pinned platform index")
        }
    }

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

    private fun entryText(zip: ZipFile, name: String): String {
        val entry = requireNotNull(zip.getEntry(name)) { "the production jar lacks $name" }
        return zip.getInputStream(entry).use { it.readBytes().decodeToString() }
    }

    private fun packagedJar(): Path {
        val path = System.getProperty(PACKAGED_JAR_PROPERTY)?.let(Path::of)
        assumeTrue(path != null && Files.isRegularFile(path), "runs under :app:codeModePackagedTest")
        return checkNotNull(path)
    }
}
