package splice.app.cli.gym

import splice.app.cli.END_OF_FLAGS
import splice.app.gym.DEFAULT_EPISODE_CAPACITY
import splice.app.gym.protocol.HandoffWire
import splice.app.gym.supervisor.GymChildCommand
import splice.app.gym.supervisor.GymSupervisorConfig
import splice.app.gym.supervisor.GymSupervisorScope
import java.nio.file.Path

private const val EPISODE_FLAG = "--episode-id"
private const val MAX_EPISODES_FLAG = "--max-episodes"
private const val MAX_ORDINAL = "--max-ordinal"
private const val GYM_MANIFEST_FLAG = "--manifest"

private val required = setOf("--gym", "--server-origin", "--command", "--inference-key-file", "--output", "--run-id")
private val options = required +
    setOf(MAX_EPISODES_FLAG, MAX_ORDINAL, GYM_MANIFEST_FLAG, EPISODE_FLAG, "--work-dir", "--queue-capacity")

internal object GymSuperviseArgs {
    fun parse(args: List<String>): GymSupervisorConfig {
        val split = args.indexOf(END_OF_FLAGS)
        require(split > 0 && split % 2 == 0) { "Expected supervisor options followed by -- and Gym arguments" }
        val pairs = args.take(split).chunked(2)
        val flags = mutableMapOf<String, String>()
        val episodes = mutableListOf<String>()
        for ((flag, value) in pairs) {
            require(flag in options && flag !in flags) { "Unknown or duplicate supervisor option" }
            require(value.isNotBlank() && !value.startsWith("--") && '\u0000' !in value) { "Missing option value" }
            if (flag == EPISODE_FLAG) episodes.add(value) else flags[flag] = value
        }
        require(flags.keys.containsAll(required)) { "Missing required supervisor option" }
        val child = GymChildCommand(flags.getValue("--gym"), args.drop(split + 1), flags["--work-dir"])
        return GymSupervisorConfig(
            flags.getValue("--server-origin"),
            flags.getValue("--command"),
            Path.of(flags.getValue("--inference-key-file")),
            Path.of(flags.getValue("--output")),
            scope(flags, episodes),
            child,
            flags["--queue-capacity"]?.let { positive(it) } ?: DEFAULT_EPISODE_CAPACITY.toInt(),
        )
    }

    private fun scope(flags: Map<String, String>, episodes: List<String>): GymSupervisorScope {
        val run = flags.getValue("--run-id")
        val count = flags[MAX_EPISODES_FLAG]
        val ordinal = flags[MAX_ORDINAL]
        if (count == null) {
            require(ordinal == null) { "An ordinal bound requires an episode count" }
            return GymManifest(run).allowList(flags[GYM_MANIFEST_FLAG], episodes)
        }
        require(episodes.isEmpty() && GYM_MANIFEST_FLAG !in flags) { "Choose one episode scope" }
        val limit = positive(count)
        val maximum = if (ordinal == null) limit.toULong() else requireNotNull(HandoffWire.ordinal(ordinal))
        return GymSupervisorScope.BoundedCount(run, limit, maximum)
    }

    private fun positive(text: String): Int = requireNotNull(
        text.toIntOrNull()?.takeIf { it > 0 && it.toString() == text },
    )
}
