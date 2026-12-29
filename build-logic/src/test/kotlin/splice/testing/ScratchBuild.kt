// A real Gradle build of a scratch project, run by this repository's own wrapper with build-logic's compiled classes on its
// build script's classpath. It has its own project directory, so it needs no turn in the checkout's Gradle slot.
package splice.testing

import java.nio.file.Files
import java.nio.file.Path

/** What a finished build left: its exit status and everything it printed. */
data class FinishedBuild(val status: Int, val output: String)

/** A scratch project in [dir] whose build script is [script]. [buildLogic] is any class of build-logic's own. */
class ScratchBuild(private val dir: Path, buildLogic: Class<*>, script: String) {
    init {
        val classes = Path.of(buildLogic.protectionDomain.codeSource.location.toURI())
        Files.writeString(dir.resolve("settings.gradle.kts"), "rootProject.name = \"scratch\"\n")
        Files.writeString(
            dir.resolve("build.gradle.kts"),
            "buildscript { dependencies { classpath(files(\"$classes\")) } }\n$script\n",
        )
    }

    /** Runs [tasks], the rest of them too when one fails. */
    fun run(tasks: Collection<String>): FinishedBuild {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val wrapper = Path.of("../gradle/wrapper/gradle-wrapper.jar").toAbsolutePath().normalize().toString()
        val gradle = listOf(java, "-jar", wrapper, "--no-daemon", "--console=plain", "--continue")
        val process = ProcessBuilder(gradle + tasks).directory(dir.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        return FinishedBuild(process.waitFor(), output)
    }
}
