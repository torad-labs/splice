// A build that holds no code-mode host for the machine it runs on, read by the commands a person and the installer
// run: `splice doctor` and `splice check-code-mode`, each a child JVM on the app's main class. On Dec 15, 2026 a jar
// built on a Mac was installed on a Linux server; `splice doctor` passed every row and every tool call on the ChatGPT
// provider then failed. The build here is this test's own classpath with every platform's host taken out of the one
// entry that holds them, which is what a jar made for another machine is to this one: the list of platforms the tree
// pins a host for stays, so the build still knows a build for this machine would hold one.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

private const val NATIVE_ROOT = "splice/codemode/native/"
private const val PLATFORM_INDEX = NATIVE_ROOT + "platforms"
private val CODE_MODE_SELECTORS = listOf("SPLICE_", "CLAUDEX_", "XDG_", "CONTROL_")
private const val BUILD_CHILD_SECONDS = 120L

// A ChatGPT sign-in, which has code mode on unless splice.toml turns it off.
private const val CHATGPT_PROVIDER = """
[providers.codex]
dialect = "openai-responses"
base_url = "https://chatgpt.com/backend-api/codex"
auth = { kind = "chatgpt-oauth" }
"""

class DoctorCodeModeBuildTest {

    private data class Ran(val exit: Int, val stdout: String)

    @Test
    fun `doctor fails a build made for another machine, naming the platform and the fix`(@TempDir tmp: Path) {
        val ran = splice(tmp, withoutHosts(tmp), "doctor")

        assertNotEquals(0, ran.exit, ran.stdout)
        val lines = ran.stdout.lines()
        val at = lines.indexOf("  ✗ code mode")
        assertTrue(at >= 0, ran.stdout)
        assertTrue(
            Regex(
                "      this build cannot run code mode on this machine: This splice artifact has no pinned native " +
                    "code-mode host for [a-z]+-[a-z0-9]+\\. Models that run tools only through code mode fail every " +
                    "tool call on codex\\.",
            ).matches(lines[at + 1]),
            lines[at + 1],
        )
        assertEquals(
            "      fix   install this machine's release build (the release installer takes it), " +
                "or build the jar with -Psplice.allPlatforms=true",
            lines[at + 2],
        )
    }

    @Test
    fun `doctor passes the row on the build this machine made`(@TempDir tmp: Path) {
        val ran = splice(tmp, System.getProperty("java.class.path"), "doctor")

        assertTrue("  ✓  code mode  this build holds this machine's host (codex)" in ran.stdout.lines(), ran.stdout)
    }

    @Test
    fun `the installer's question is refused by a build made for another machine and passed by this one`(
        @TempDir tmp: Path,
    ) {
        val other = splice(tmp.resolve("other"), withoutHosts(tmp), "check-code-mode")

        assertEquals(3, other.exit, other.stdout)
        assertTrue("no pinned native code-mode host for" in other.stdout, other.stdout)
        assertTrue("-Psplice.allPlatforms=true" in other.stdout, other.stdout)

        val own = splice(tmp.resolve("own"), System.getProperty("java.class.path"), "check-code-mode")

        assertEquals(Ran(0, ""), own)
    }

    /** `splice <verb>` on [classpath], in a home of its own whose splice.toml has a ChatGPT sign-in. */
    private fun splice(tmp: Path, classpath: String, verb: String): Ran {
        val home = Files.createDirectories(tmp.resolve("home"))
        val port = TestPorts.reserve()
        val config = Files.createDirectories(home.resolve(".config").resolve("splice")).resolve("splice.toml")
        Files.writeString(config, "[daemon]\ncontrol_port = $port\n$CHATGPT_PROVIDER")
        val output = tmp.resolve("$verb.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            classpath,
            "splice.app.MainKt",
            verb,
        ).directory(tmp.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(output.toFile())
        builder.environment().apply {
            keys.removeIf { key -> CODE_MODE_SELECTORS.any(key::startsWith) }
            put("HOME", home.toString())
            put("NO_COLOR", "1")
            // A port nothing listens on, so doctor finds no daemon to read.
            put("SPLICE_CONTROL_PORT", port.toString())
        }
        val process = builder.start()
        try {
            assertTrue(
                process.waitFor(BUILD_CHILD_SECONDS, TimeUnit.SECONDS),
                "splice $verb ran past $BUILD_CHILD_SECONDS s",
            )
        } finally {
            process.destroyForcibly()
        }
        return Ran(process.exitValue(), Files.readString(output))
    }

    /** This JVM's classpath with every platform's host removed from the entry that holds them. */
    private fun withoutHosts(tmp: Path): String {
        val entries = System.getProperty("java.class.path").split(File.pathSeparator).map(Path::of)
        val holder = entries.singleOrNull(::holdsHosts)
            ?: error("one classpath entry should hold $PLATFORM_INDEX, the list every build stages beside its hosts")
        val stripped = if (holder.isDirectory()) strippedFolder(holder, tmp) else strippedJar(holder, tmp)
        return entries.joinToString(File.pathSeparator) { (if (it == holder) stripped else it).toString() }
    }

    private fun holdsHosts(entry: Path): Boolean = when {
        entry.isDirectory() -> entry.resolve(PLATFORM_INDEX).isRegularFile()
        // A classpath also lists files that are no archive (a native library, a pom); only a jar can hold the list.
        entry.isRegularFile() && entry.toString().endsWith(".jar") ->
            ZipFile(entry.toFile()).use { it.getEntry(PLATFORM_INDEX) != null }
        else -> false
    }

    /** A host is every file one level below the folder of platforms; the list of platforms sits in it and stays. */
    private fun isHost(name: String): Boolean = name.startsWith(NATIVE_ROOT) && '/' in name.removePrefix(NATIVE_ROOT)

    private fun strippedJar(jar: Path, tmp: Path): Path {
        val target = Files.createDirectories(tmp.resolve("build")).resolve("built-for-another-machine.jar")
        ZipFile(jar.toFile()).use { source -> writeWithoutHosts(source, target) }
        return target
    }

    private fun writeWithoutHosts(source: ZipFile, target: Path) {
        ZipOutputStream(Files.newOutputStream(target)).use { out ->
            for (entry in source.entries().asSequence().filterNot { isHost(it.name) }) {
                out.putNextEntry(ZipEntry(entry.name))
                out.write(source.getInputStream(entry).use { it.readBytes() })
                out.closeEntry()
            }
        }
    }

    private fun strippedFolder(folder: Path, tmp: Path): Path {
        val target = Files.createDirectories(tmp.resolve("build").resolve("built-for-another-machine"))
        Files.walk(folder).use { walk ->
            walk.filter { it.isRegularFile() }.forEach { file ->
                val name = folder.relativize(file).joinToString("/")
                if (!isHost(name)) {
                    val copy = target.resolve(name)
                    Files.createDirectories(copy.parent)
                    Files.copy(file, copy)
                }
            }
        }
        return target
    }
}
