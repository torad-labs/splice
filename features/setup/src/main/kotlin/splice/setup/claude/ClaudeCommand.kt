// NEW: door-default (docs/specs/door-default.md, decision 1). `splice claude`: how the terminal's `claude` runs on the
// Splice gateway, and the verbs that move it. The daemon holds the lane and the key, so every verb asks the running
// daemon (DoorClient) and prints its answer.
//
//   splice claude [--json]                    the gateway's models and the providers left out and why, and the model
//                                             a session starts on
//   splice claude door [--model <selector>]   put `claude` on the Splice gateway, starting on <selector> when named
//
// Commands an earlier release linked (a provider's own command such as `claudex`) are old commands. These move them
// out of the way, bring them back, and check the machine:
//
//   splice claude retire <command|key>... | --all    an old command and splice's settings into a dated backup
//   splice claude restore <command|key>... | --all   back from the newest backup, exactly as they were
//   splice claude check [--json]                     how Claude Code starts here, and what list each start gets
package splice.setup.claude

import splice.client.resume.LINK_REPAIR_OPTION
import splice.client.resume.LinkRepair
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.launch.install.ClaudeOffSplice
import splice.setup.DaemonRecovery
import splice.setup.desktop.DoorClient
import splice.setup.desktop.DoorVerbs

public const val CLAUDE_USAGE: String = "[--json] | door [--model <selector>] | retire <command|key>... | " +
    "use [<path>] | unwrap [<path>] | retire --all | restore <command|key>... | restore --all | check [--json]; " +
    "retire and restore take --anyway"

internal class ClaudeCommand(
    env: EnvReader,
    private val out: TerminalOutput,
    err: TerminalOutput,
    daemon: DaemonRecovery,
) {
    private val program = ClaudeOffSplice(env, out)
    private val client = DoorClient("claude", env, err, daemon)
    private val verbs = DoorVerbs(
        client,
        out,
        ClaudeSaid(out),
        opens = "door",
        plain = emptySet(),
        usage = "splice claude $CLAUDE_USAGE",
        // The daemon's PATH is its service manager's: which Claude Code this shell runs, and whether it would reach
        // splice's `claude`, only this shell's PATH says (ClaudeLink).
        sent = env("PATH")?.let { mapOf("path" to it) }.orEmpty(),
    )
    private val retire = ClaudeRetire(client, out)
    private val check = ClaudeCheck(client, env, out)

    fun run(args: List<String>): Int = when (args.firstOrNull()) {
        "use", "unwrap" -> program.run(args.first(), args.drop(1))
        RETIRE, RESTORE -> retire.run(args.first(), args.drop(1))
        CHECK_VERB -> check.run(args.drop(1))
        LINK_REPAIR_OPTION -> LinkRepair().apply(args.drop(1), out)
        else -> verbs.run(args)
    }
}

private const val RETIRE = "retire"
private const val RESTORE = "restore"
private const val CHECK_VERB = "check"
