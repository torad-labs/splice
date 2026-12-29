// NEW (discipline L4): compiles one fixture with the shipped plugin. Drives K2JVMCompiler in-process against a fixture
// file with -Xplugin=<this module's jar> (path from the system property the test task sets) and -cp=<test JVM
// classpath> (which already carries :core, so the fixtures resolve @MustConsume).
package splice.firchecks

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

internal data class CompileResult(val exitCode: ExitCode, val output: String)

/** Compiles the fixtures under the test resource directory [fixtures], writing sources and classes under [workDir]. */
internal class FixtureCompiler(private val fixtures: String, private val workDir: Path) {
    fun compile(resource: String, fileName: String): CompileResult {
        val pluginJar = requireNotNull(System.getProperty("splice.firChecksPluginJar")) {
            "system property splice.firChecksPluginJar (set by the test task) is missing"
        }
        val source = requireNotNull(javaClass.getResourceAsStream("/$fixtures/$resource")) {
            "fixture resource not found on the test classpath: $fixtures/$resource"
        }.bufferedReader().use { it.readText() }

        val srcFile = workDir.resolve(fileName)
        srcFile.writeText(source)
        val outDir = Files.createDirectories(workDir.resolve("out"))

        val buffer = ByteArrayOutputStream()
        val exit = PrintStream(buffer, true, Charsets.UTF_8).use { out ->
            K2JVMCompiler().exec(
                out,
                "-Xplugin=$pluginJar",
                "-cp", System.getProperty("java.class.path"),
                "-d", outDir.toString(),
                "-no-stdlib",
                "-no-reflect",
                srcFile.toString(),
            )
        }
        return CompileResult(exit, buffer.toString(Charsets.UTF_8))
    }
}
