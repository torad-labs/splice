package splice.app.cli.gym

import splice.app.cli.END_OF_FLAGS
import splice.app.gym.DEFAULT_EPISODE_CAPACITY
import splice.app.gym.protocol.HandoffWire
import splice.app.gym.supervisor.GymChildCommand
import splice.app.gym.supervisor.GymSupervisorConfig
import splice.app.gym.supervisor.GymSupervisorScope
import splice.core.turn.ToolSurfacePolicy
import java.nio.file.Path

private const val EPISODE_FLAG = "--episode-id"
private const val MAX_EPISODES_FLAG = "--max-episodes"
private const val MAX_ORDINAL = "--max-ordinal"
private const val GYM_MANIFEST_FLAG = "--manifest"

private val required = setOf("--gym", "--server-origin", "--command", "--inference-key-file", "--output", "--run-id")
private val options = required + GymPolicyOptions.names +
    setOf(MAX_EPISODES_FLAG, MAX_ORDINAL, GYM_MANIFEST_FLAG, EPISODE_FLAG, "--work-dir", "--queue-capacity")

internal object GymSuperviseArgs {
    fun parse(args: List<String>): GymSupervisorConfig {
        val split = args.indexOf(END_OF_FLAGS)
        require(split > 0) { "Expected supervisor options followed by -- and Gym arguments" }
        val values = options(args.take(split))
        val policy = GymPolicyOptions.policy(values)
        val flags = values.filterKeys { it != EPISODE_FLAG && it !in GymPolicyOptions.names }
            .mapValues { it.value.single() }
        val episodes = values[EPISODE_FLAG].orEmpty()
        require(flags.keys.containsAll(required)) { "Missing required supervisor option" }
        val child = GymChildCommand(flags.getValue("--gym"), args.drop(split + 1), flags["--work-dir"])
        return GymSupervisorConfig(
            flags.getValue("--server-origin"),
            flags.getValue("--command"),
            Path.of(flags.getValue("--inference-key-file")),
            Path.of(flags.getValue("--output")),
            scope(flags, episodes, policy),
            child,
            flags["--queue-capacity"]?.let { positive(it) } ?: DEFAULT_EPISODE_CAPACITY.toInt(),
        )
    }

    private fun options(args: List<String>): Map<String, List<String>> {
        val values = mutableMapOf<String, MutableList<String>>()
        val repeatable = GymPolicyOptions.repeatable + EPISODE_FLAG
        var index = 0
        while (index < args.size) {
            val flag = args[index++]
            require(flag in options) { "Unknown supervisor option" }
            require(flag in repeatable || flag !in values) { "Duplicate supervisor option" }
            val next = args.getOrNull(index)
            val bare = flag == GymPolicyOptions.COMPACT_FLAG && next?.startsWith("--") != false
            val value = if (bare) "true" else args.getOrNull(index++).orEmpty()
            require(value.isNotBlank() && !value.startsWith("--")) { "Missing option value" }
            require('\u0000' !in value) { "Invalid option value" }
            values.getOrPut(flag) { mutableListOf() }.add(value)
        }
        return values
    }

    private fun scope(
        flags: Map<String, String>,
        episodes: List<String>,
        policy: ToolSurfacePolicy?,
    ): GymSupervisorScope {
        val run = flags.getValue("--run-id")
        val count = flags[MAX_EPISODES_FLAG]
        val ordinal = flags[MAX_ORDINAL]
        if (count == null) {
            require(ordinal == null) { "An ordinal bound requires an episode count" }
            return GymManifest(run, policy).allowList(flags[GYM_MANIFEST_FLAG], episodes)
        }
        require(episodes.isEmpty() && GYM_MANIFEST_FLAG !in flags) { "Choose one episode scope" }
        val limit = positive(count)
        val maximum = if (ordinal == null) limit.toULong() else requireNotNull(HandoffWire.ordinal(ordinal))
        return GymSupervisorScope.BoundedCount(run, limit, maximum, policy)
    }

    private fun positive(text: String): Int = requireNotNull(
        text.toIntOrNull()?.takeIf { it > 0 && it.toString() == text },
    )
}
