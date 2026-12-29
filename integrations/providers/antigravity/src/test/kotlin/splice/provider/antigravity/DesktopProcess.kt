// DesktopAcp in a process of its own, as Claude Desktop runs it: a command line, an environment, and Desktop's lines
// over standard input and output. The scripted agy and Desktop's side of the pipes are AgyRig's.
package splice.provider.antigravity

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

internal object DesktopProcess {
    /** Runs the session of [rig] on [agy], started with Desktop's [args], while [drive] is Desktop; every line Desktop
     *  received. What the session logged is added to the rig's. */
    fun run(
        rig: AgyRig,
        agy: ScriptedAgy,
        args: List<String> = rigArgs,
        drive: suspend AgyDriver.() -> Unit,
    ): SeenOut {
        val script = rig.lay(agy)
        val errors = rig.home.resolveSibling("desktop.err")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val main = listOf(java, "-cp", System.getProperty("java.class.path"), javaClass.name, script.toString())
        val process = ProcessBuilder(main + args)
            .directory(rig.project.toFile())
            .redirectError(errors.toFile())
            .apply {
                environment().clear()
                environment()["PATH"] = System.getenv("PATH")
                environment()["HOME"] = rig.home.toString()
            }
            .start()
        val driver = AgyDriver(process.outputStream)
        return runBlocking {
            withTimeout(RIG_DEADLINE_MS) {
                try {
                    val reading = launch(Dispatchers.IO) {
                        process.inputStream.copyTo(driver.stdout)
                        driver.ended()
                    }
                    driver.running = async(Dispatchers.IO) { process.waitFor() }
                    driver.drive()
                    driver.close()
                    check(driver.running.await() == 0) { "the session failed: ${Files.readString(errors)}" }
                    reading.join()
                    driver.drain()
                    rig.logged.append(Files.readString(errors))
                    SeenOut(driver.seen.toList(), driver.raw.toList())
                } finally {
                    process.destroyForcibly()
                }
            }
        }
    }

    /** The session's process: its first argument is agy's script, the rest Desktop's command line. */
    @JvmStatic
    fun main(args: Array<String>) {
        val session = DesktopAcp(
            args.drop(1),
            Path.of("").toAbsolutePath(),
            EnvReader { System.getenv(it) },
            Dispatchers.IO,
            LogSink { System.err.print(it) },
            agy = listOf("sh", args.first()),
        )
        exitProcess(runBlocking { session.run(System.`in`, System.out) })
    }
}
