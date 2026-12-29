package splice.lifecycle.units

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/** The host's `systemd-analyze` over the unit folders of a test's stand-in user manager in [root]. */
internal class SystemdAnalyze(private val root: Path) {
    val home: Path = Files.createDirectories(root.resolve("home"))

    /** What it says about [names] when it loads them by name from [root]'s config and data folders; null where it is not
     *  installed. An answer that never comes, or a refusal that names none of them, fails the test. */
    fun complaints(names: Collection<String>): List<String>? {
        val run = Files.createDirectories(root.resolve("run"))
        Files.setPosixFilePermissions(run, PosixFilePermissions.fromString("rwx------"))
        val said = root.resolve("systemd-analyze.txt")
        val builder = ProcessBuilder(listOf("systemd-analyze", "--user", "verify") + names)
            .redirectErrorStream(true).redirectOutput(said.toFile())
        builder.environment().putAll(
            mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to root.resolve("config").toString(),
                "XDG_DATA_HOME" to root.resolve("data").toString(),
                "XDG_RUNTIME_DIR" to run.toString(),
            ),
        )
        val process = try {
            builder.start()
        } catch (absent: IOException) {
            HandledFailures.record("systemd_analyze.absent", absent)
            return null
        }
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        val answer = Files.readString(said)
        assertTrue(finished, "systemd-analyze did not finish: $answer")
        val named = answer.lines().filter { line -> names.any { it in line } }
        assertTrue(process.exitValue() == 0 || named.isNotEmpty(), "systemd-analyze could not check the units: $answer")
        return named
    }
}
