// NEW: side-by-side-launchers. `splice launch claude [args...]` and `splice launch claude-desktop [args...]`:
// launches Claude Code CLI (backed by a named seatd seat with automatic peer registration) or Claude Desktop
// side-by-side on Splice's door without wrapping or altering the user's default `claude` CLI or Desktop app.
// ChatGPT (Splice): `splice launch chatgpt-desktop [args...]` opens the ChatGPT desktop app the same way, on a home
// and profile of its own and on the gateway, beside the person's own.
package splice.sessions.command.launch

import splice.core.terminal.TerminalOutput

public const val LAUNCH_USAGE: String =
    "claude [--name <seat>] [--cwd|--work-dir <dir>] [--model <model>] [--profile <name>] " +
        "[--detach] [--brief <text>] [--json] [--direct] [--fail-if-exhausted] [--] [args...] | " +
        "claude-desktop [args...] | chatgpt-desktop [args...]"

/** Opens a desktop app beside the person's own, on splice. */
public fun interface DesktopBeside {
    public fun launch(args: List<String>): Int
}

/** The desktop apps `splice launch` opens: Claude Desktop on splice's door and the ChatGPT app on its gateway. */
public data class DesktopApps(public val claude: DesktopBeside, public val chatgpt: DesktopBeside)

internal class LaunchCommand(
    out: TerminalOutput,
    private val err: TerminalOutput,
    private val desktop: DesktopApps,
    deps: LaunchDependencies,
) {
    private val claude = ClaudeSeatLauncher(out, err, deps)

    fun run(args: List<String>): Int = when (args.firstOrNull()) {
        TARGET_CLAUDE -> claude.launch(args.drop(1))
        TARGET_CLAUDE_DESKTOP -> desktop.claude.launch(args.drop(1))
        TARGET_CHATGPT_DESKTOP -> desktop.chatgpt.launch(args.drop(1))
        else -> {
            err.line("usage: splice launch $LAUNCH_USAGE")
            2
        }
    }
}

private const val TARGET_CLAUDE = "claude"
private const val TARGET_CLAUDE_DESKTOP = "claude-desktop"
private const val TARGET_CHATGPT_DESKTOP = "chatgpt-desktop"
