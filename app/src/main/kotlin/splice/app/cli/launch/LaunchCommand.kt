// NEW: side-by-side-launchers. `splice launch claude [args...]` and `splice launch claude-desktop [args...]`:
// launches Claude Code CLI (backed by a named seatd seat with automatic peer registration) or Claude Desktop
// side-by-side on Splice's door without wrapping or altering the user's default `claude` CLI or Desktop app.
package splice.app.cli.launch

import splice.app.desktop.setup.SideBySideDesktop
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader

internal const val LAUNCH_USAGE: String =
    "claude [--name <seat>] [--cwd|--work-dir <dir>] [--model <model>] [--profile <name>] " +
        "[--detach] [--brief <text>] [--json] [--direct] [--fail-if-exhausted] [--] [args...] | " +
        "claude-desktop [args...]"

internal class LaunchCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput = TerminalOutput { println(it) },
    private val err: TerminalOutput = TerminalOutput(System.err::println),
    private val desktop: SideBySideDesktop = SideBySideDesktop(env, out, err),
    private val deps: LaunchDependencies = DefaultLaunchDependencies.create(env),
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
