// NEW: 0.8.0. The exit code every command shares when it stopped because a person still has to answer something, so a
// script can tell that from a failure (1) and from findings in splice.toml (3). The message names the option that
// answers.
package splice.core.terminal

/** An answer is still needed, and nothing was done without it. */
public const val ANSWER_NEEDED_EXIT: Int = 4
