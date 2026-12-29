// NEW: terminal launch profiles (issue #791, comment §4). `splice launch claude [--profile <name>] [args...]`: the
// side-by-side launch on the door, in the profile's folder when `--profile` names one. `--profile <name>` and
// `--profile=<name>` are splice's own words, taken out before the rest goes to Claude Code, which has no such option;
// one that another option takes as its value, or that follows `--`, is Claude Code's as written.
package splice.launch.recipe

import splice.client.ClaudeArgv

internal class SideBySideLaunch(private val door: ClaudeDoor) {
    /** What runs for [args]: [plain], the door's side-by-side launch, or the profile's, with the arguments Claude Code
     *  is given; or why nothing runs. [inheritedConfigDir], the launching shell's CLAUDE_CONFIG_DIR, goes to the
     *  profile's rebuild. */
    suspend fun start(plain: DoorLaunchSpec, args: List<String>, inheritedConfigDir: String? = null): Started {
        val split = split(args)
        split.problem?.let { return Started.Refused(it) }
        val name = split.profile ?: return Started.Ready(plain, split.rest)
        return when (val launch = door.launchProfile(name, plain, inheritedConfigDir)) {
            is ProfileLaunch.Ready -> Started.Ready(launch.spec, split.rest)
            is ProfileLaunch.Refused -> Started.Refused(launch.reason)
        }
    }

    /** [args] with `--profile` taken out, where Claude Code would read an option. */
    fun split(args: List<String>): Split {
        val taken = mutableSetOf<Int>()
        val named = ClaudeArgv.placed(args).filter { it.name == PROFILE }.map { option ->
            taken += option.index
            option.attached ?: args.getOrNull(option.index + 1)?.takeUnless { it.startsWith("-") }
                ?.also { taken += option.index + 1 }
        }
        val problem = when {
            named.any { it.isNullOrBlank() } -> NEEDS_NAME
            named.size > 1 -> TWICE
            else -> null
        }
        if (problem != null) return Split(null, args, problem)
        return Split(named.singleOrNull(), args.filterIndexed { at, _ -> at !in taken }, null)
    }

    /** [profile] named, the [rest] for Claude Code, or the [problem] with the words. */
    data class Split(val profile: String?, val rest: List<String>, val problem: String?)

    sealed class Started {
        data class Ready(val spec: DoorLaunchSpec, val args: List<String>) : Started()

        data class Refused(val reason: String) : Started()
    }
}

private const val PROFILE = "--profile"
private const val NEEDS_NAME =
    "splice: --profile needs a profile's name: --profile <name>, a [launch.profiles.<name>] in splice.toml"
private const val TWICE = "splice: --profile is given twice; name one profile"
