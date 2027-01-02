// NEW: side-by-side-launchers. `splice launch claude [args...]` and `splice launch claude-desktop [args...]`:
// launches Claude Code CLI (backed by a named seatd seat with automatic peer registration) or Claude Desktop
// side-by-side on Splice's door without wrapping or altering the user's default `claude` CLI or Desktop app.
package splice.sessions.command.launch

import splice.core.terminal.TerminalOutput

public const val LAUNCH_USAGE: String =
    "claude [--name <seat>] [--cwd|--work-dir <dir>] [--model <model>] [--profile <name>] " +
        "[--detach] [--brief <text>] [--json] [--direct] [--fail-if-exhausted] [--] [args...] | " +
        "claude-desktop [args...]"

/** Opens Claude Desktop beside the person's own, on splice's door. */
public fun interface DesktopBeside {
    public fun launch(args: List<String>): Int
}

internal class LaunchCommand(
    out: TerminalOutput,
    private val err: TerminalOutput,
    private val desktop: DesktopBeside,
    deps: LaunchDependencies,
) {
    private val claude = ClaudeSeatLauncher(out, err, deps)

    fun run(args: List<String>): Int = when (args.firstOrNull()) {
        TARGET_CLAUDE -> claude.launch(args.drop(1))
        TARGET_CLAUDE_DESKTOP -> desktop.launch(args.drop(1))
        else -> {
            err.line("usage: splice launch $LAUNCH_USAGE")
            2
        }
    }
}

private const val TARGET_CLAUDE = "claude"
private const val TARGET_CLAUDE_DESKTOP = "claude-desktop"
