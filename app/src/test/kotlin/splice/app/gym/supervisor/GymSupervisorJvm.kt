package splice.app.gym.supervisor

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import splice.app.cli.AdminSupport
import splice.app.cli.Cli
import splice.app.cli.gym.GymSuperviseArgs
import splice.core.util.EnvReader
import splice.core.util.SecureFile
import splice.lifecycle.gym.GymPosixLoadResult
import splice.lifecycle.gym.GymPosixSupport
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal data class GymTrial(
    val mode: String,
    val run: String = UUID.randomUUID().toString(),
    val first: String = UUID.randomUUID().toString(),
    val second: String = UUID.randomUUID().toString(),
) {
    val ids = listOf(first, second)
}

internal class GymReport(
    val output: Path,
    val lines: List<String>,
    private val exit: Int,
    val descriptors: Long,
) {
    val report = lines.single { it.startsWith("splice gym: ") }

    fun success() = assertEquals(0, exit, report)

    fun refused(reason: String) {
        assertEquals(1, exit, report)
        assertTrue("splice gym: $reason;" in report, report)
    }
}

// The daemon refuses its own PID. Keep a separate real launcher alive across assertions:
// otherwise the daemon would revoke on process exit and hide a missing supervisor DELETE.
internal class GymSupervisorJvm(
    private val home: Path,
    control: Int,
    private val listen: Int,
    private val key: String,
    private val management: String,
    private val command: String = "box",
) : AutoCloseable {
    private val actor = installActor()
    private val process = ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp",
        System.getProperty("codeMode.testClasspath", System.getProperty("java.class.path")),
        GymSupervisorProcess::class.java.name,
    ).apply {
        redirectErrorStream(true)
        environment().apply {
            clear()
            put("HOME", home.toString())
            put("SPLICE_CONFIG", home.resolve("splice.toml").toString())
            put("SPLICE_STATE_DIR", home.resolve("state").toString())
            put("SPLICE_CONTROL_PORT", control.toString())
            put("OPENAI_API_KEY", "ambient-sentinel")
        }
    }.start()
    private val input = process.outputStream.bufferedWriter()
    private val messages = LinkedBlockingQueue<String>()

    init {
        Thread.startVirtualThread {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach(messages::add) }
            messages.add("EOF")
        }
    }

    private fun installActor(): Path {
        val arch = when (System.getProperty("os.arch")) {
            "amd64", "x86_64" -> "x86_64"
            "arm64", "aarch64" -> "aarch64"
            else -> error("Unsupported Gym platform")
        }
        val path = home.resolve("fake gym actor")
        val resource = "/native/gym-supervisor/linux-$arch/fake_gym_actor"
        checkNotNull(javaClass.getResourceAsStream(resource)).use { Files.copy(it, path) }
        return Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
    }

    fun submit(
        trial: GymTrial,
        entry: String = "gym",
        credential: String = key,
        scope: List<String> = listOf("--max-episodes", "2"),
        onGrant: () -> Unit = {},
    ): GymReport {
        val file = home.resolve(UUID.randomUUID().toString())
        SecureFile.createNew0600(file, "$credential\n".encodeToByteArray())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        val output = home.resolve("${trial.run}/evidence.jsonl")
        val model = if (entry == "gym") "run-model" else "eval-model"
        val argv = listOf(
            entry, "supervise", "--gym", actor.toString(), "--command", command,
            "--server-origin", "http://127.0.0.1:$listen", "--inference-key-file", file.toString(),
            "--output", output.toString(), "--run-id", trial.run,
        ) + scope + listOf("--", model, "--splice-correlation", "--decision-events", "--scenario") +
            listOf(trial.mode, trial.run, trial.first, trial.second)
        input.appendLine(Json.encodeToString(argv))
        input.flush()
        return readReport(trial, output, credential, onGrant)
    }

    private fun readReport(trial: GymTrial, output: Path, credential: String, onGrant: () -> Unit): GymReport {
        val secrets = listOf(management, credential, key)
        val lines = mutableListOf<String>()
        while (true) {
            val line = messages.poll(60, TimeUnit.SECONDS) ?: error("No supervisor result for ${trial.mode}")
            assertTrue(secrets.none { it in line })
            check(line != "EOF") { "Supervisor stopped before reporting ${trial.mode}: $lines" }
            if (line.startsWith("result ")) {
                val (_, code, count) = line.split(' ')
                if (Files.exists(output)) {
                    val text = Files.readString(output)
                    assertTrue(secrets.none { it in text })
                    assertFalse("sentinel" in text)
                }
                return GymReport(output, lines, code.toInt(), count.toLong())
            }
            lines.add(line)
            if (line == "grant ${trial.first}") onGrant()
        }
    }

    override fun close() {
        input.close()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        assertEquals(0, process.exitValue())
    }
}

internal object GymSupervisorProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val held = List(8) { Files.newInputStream(Path.of("/dev/null")) }
        try {
            check(Files.exists(Path.of("/proc/self/fd/5")))
            for (line in generateSequence(::readlnOrNull)) {
                val argv = Json.decodeFromString<List<String>>(line)
                val code = runBlocking {
                    if (argv.first() == "gym") Cli().runCli(argv.toTypedArray()) else direct(argv.drop(2))
                }
                val descriptors = Files.list(Path.of("/proc/self/fd")).use { it.count() }
                println("result $code $descriptors")
            }
        } finally {
            held.forEach { it.close() }
        }
    }

    private suspend fun direct(args: List<String>): Int {
        val env = EnvReader(System::getenv)
        val bridge = (GymPosixSupport.load() as GymPosixLoadResult.Available).bridge
        val io = ProcessDispatchers().io()
        val result = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher().use { readers ->
            val supervisor = GymSupervisor(AdminSupport.controlPort(env), bridge, env, io, readers = readers)
            supervisor.run(GymSuperviseArgs.parse(args))
        }
        println("splice gym: ${result.abortReason}; ${result.childExit}; revoked: ${result.revokedEpisodes.size}")
        return result.exitCode
    }
}
