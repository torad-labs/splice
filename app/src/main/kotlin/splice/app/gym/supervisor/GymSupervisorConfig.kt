package splice.app.gym.supervisor

import splice.app.gym.DEFAULT_EPISODE_CAPACITY
import splice.app.gym.MAX_CAPACITY
import java.nio.file.Path

// why: TCP has a 16-bit port number; zero does not name an inference listener.
private const val MAX_PORT = 65_535

private val origin = Regex("""http://(?:127\.0\.0\.1|\[::1]):([1-9][0-9]{0,4})""")
private val segment = Regex("[A-Za-z0-9._-]{1,128}")

internal data class GymSupervisorConfig(
    val serverOrigin: String,
    val command: String,
    val inferenceKeyFile: Path,
    val outputPath: Path,
    val scope: GymSupervisorScope,
    val child: GymChildCommand,
    val queueCapacity: Int = DEFAULT_EPISODE_CAPACITY.toInt(),
) {
    init {
        val port = origin.matchEntire(serverOrigin)?.groupValues?.get(1)?.toInt() ?: 0
        require(port in 1..MAX_PORT) { "Expected a loopback HTTP origin with a port" }
        require(segment.matches(command) && command != "." && command != "..") { "Invalid Chat command" }
        require(queueCapacity in 1..MAX_CAPACITY) { "Invalid queue capacity" }
    }
}

internal class GymChildCommand(val execPath: String, childArgs: List<String>, val workDir: String? = null) {
    val argv = listOf(execPath) + childArgs

    init {
        require(execPath.isNotBlank() && argv.none { '\u0000' in it } && '\u0000' !in workDir.orEmpty()) {
            "Invalid executable, arguments or working directory"
        }
        require(childArgs.firstOrNull() in setOf("run-model", "eval-model")) { "Expected run-model or eval-model" }
        val options = childArgs.takeWhile { it != "--" }.map { it.substringBefore('=') }
        require("--splice-correlation" in options && "--decision-events" in options) {
            "Gym must opt into correlation and decision events"
        }
    }

    fun containsKey(key: String): Boolean = argv.any { key in it } || key in workDir.orEmpty()

    override fun toString(): String = "GymChildCommand(redacted)"
}
