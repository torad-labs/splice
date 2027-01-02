// NEW: v0.4.0 FEATURES.md §5 — the `splice upgrade` command line as data, its parser and usage.
// Split from UpgradeCommand.kt (concentration, 2026-09-13).
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput

/** The same answer in an unattended command, the run log and the console. */
public enum class UpgradeOption(public val flag: String, public val wire: String) {
    SET_ASIDE("--set-aside", "set_aside"),
    UNCHECKED("--unchecked", "unchecked"),
    LEAVE_OUT_BROKEN("--leave-out-broken", "leave_out_broken"),
}

/** [auto] is the daemon updater's run (UpgradeAuto): it checks the release against its sha256sums.txt only, and after the
 *  bounded wait for turns it restarts anyway. */
internal data class UpgradeArgs(
    val to: String? = null,
    val now: Boolean = false,
    val wait: Boolean = false,
    val rollback: Boolean = false,
    val auto: Boolean = false,
    val check: Boolean = false,
    val options: Set<UpgradeOption> = emptySet(),
) {
    /** --auto always names the release it found and never rolls back; --check stands alone; --now and --wait conflict. */
    val coherent: Boolean get() = autoNamed && !(now && wait) && (!check || this == UpgradeArgs(check = true))

    fun command(extra: UpgradeOption? = null): String = buildList {
        add("splice upgrade")
        if (rollback) add("--rollback")
        to?.let { add("--to $it") }
        if (wait) add("--wait")
        if (now) add("--now")
        addAll(options.map { it.flag })
        extra?.let { add(it.flag) }
    }.joinToString(" ")

    private val autoNamed: Boolean get() = !auto || (to != null && !rollback)
}

/** What a flag that takes no value sets on the parsed command line. */
private fun interface FlagSetting {
    fun applyTo(args: UpgradeArgs): UpgradeArgs
}

/** The flags that take no value, each with what it sets. */
private val FLAGS: Map<String, FlagSetting> = mapOf(
    "--now" to FlagSetting { it.copy(now = true) },
    "--wait" to FlagSetting { it.copy(wait = true) },
    "--rollback" to FlagSetting { it.copy(rollback = true) },
    "--auto" to FlagSetting { it.copy(auto = true) },
    "--check" to FlagSetting { it.copy(check = true) },
) + UpgradeOption.entries.associate { option ->
    option.flag to FlagSetting { it.copy(options = it.options + option) }
}

internal class UpgradeArgParser(private val output: TerminalOutput) {
    fun parse(args: List<String>): UpgradeArgs? {
        var parsed = UpgradeArgs()
        var i = 0
        while (i < args.size) {
            parsed = if (args[i] == "--to") {
                parsed.copy(to = args.getOrNull(i + 1) ?: return null).also { i++ }
            } else {
                FLAGS[args[i]]?.applyTo(parsed) ?: return null
            }
            i++
        }
        return parsed.takeIf { it.coherent }
    }

    fun usage(): Int {
        output.line("usage: splice upgrade [--to vX.Y.Z] [--wait] [--now] [--rollback]")
        output.line("       splice upgrade --check [--json] | splice upgrade --report [--json]")
        output.line("  " + UpgradeOption.entries.joinToString(" ") { "[${it.flag}]" })
        return 1
    }
}
