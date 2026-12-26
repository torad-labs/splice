// NEW: restoring plain claude is a file operation even when the daemon and its config are unavailable.
package splice.launch.install

import splice.client.wrap.CallerPath
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapResult
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.terminal.ANSWER_NEEDED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.config.InstallPaths
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import splice.terminal.Choice
import splice.terminal.ChoicePrompt
import splice.terminal.ConsoleConfirm
import splice.terminal.ConsolePresence
import java.nio.file.Path

/** The terminal's choice of native binary for use, unwrap and uninstall. */
public class ClaudeOffSplice(private val env: EnvReader, private val output: TerminalOutput) {
    private val install = InstallPaths(envReader = env)
    private val state = StatePaths(envReader = env).stateDir.resolve("claude-head-wrap.json")
    private val wrap = WrappedHead(UserHome.dir(env), install, WrapStateStore(state))
    private val shell = env("PATH")?.let(::CallerPath)
    private val interactive = ConsolePresence { env("SPLICE_NONINTERACTIVE") != "1" && System.console() != null }
    private val prompt = ChoicePrompt(output, interactive)

    internal fun restore(keep: Boolean) {
        if (!wrap.status().isWrapped) return
        val candidates = (wrap.claude(shell) as? ClaudeToRun.Lost)?.found.orEmpty()
        val asking = interactive() && !keep
        val target = if (asking && candidates.size > 1) choose(candidates) else null
        val declined = asking && !confirmed(candidates, target)
        if (keep || declined) {
            output.line("claude still runs splice. Keep ${install.shareDir} until you undo this with:")
            output.line("SPLICE_HEAD=splice '${install.shareDir}/splice-launch' claude unwrap")
        } else {
            restore(target, candidates)
        }
    }

    private fun confirmed(candidates: List<Path>, target: Path?): Boolean =
        if (candidates.size > 1) {
            target != null
        } else {
            ConsoleConfirm()("Put claude back on Claude Code before uninstalling splice?", true)
        }

    private fun restore(target: Path?, candidates: List<Path>) {
        output.line(wrap.unwrap(target ?: candidates.firstOrNull()).said)
        if (!interactive()) {
            candidates.drop(1).forEach {
                output.line("To use $it instead: ln -sf '$it' '${install.binDir}/claude'")
            }
        }
    }

    public fun run(action: String, args: List<String>): Int {
        if (args.size > 1) return 2
        val named = args.singleOrNull()?.let(PathProbe::spelled)?.toAbsolutePath()
        val valid = named != null && wrap.runnable(named)
        if (args.isNotEmpty() && !valid) {
            output.line("Name a runnable Claude Code program, not splice's launcher")
            return 1
        }
        return if (action == "unwrap") unwrap(named) else use(named)
    }

    private fun unwrap(named: Path?): Int {
        val lost = (wrap.claude(shell) as? ClaudeToRun.Lost)?.found.orEmpty()
        val ask = named == null && lost.size > 1 && interactive()
        val pick = if (ask) choose(lost) ?: return ANSWER_NEEDED_EXIT else named ?: lost.firstOrNull()
        output.line(wrap.unwrap(pick).said)
        return 0
    }

    private fun use(named: Path?): Int {
        val found = wrap.found(shell)
        if (named == null && found.isEmpty()) {
            output.line("No Claude Code found. Install it or run splice claude use <path>")
            return 1
        }
        val choice = named ?: choose(found) ?: return ANSWER_NEEDED_EXIT
        return when (val result = wrap.use(choice)) {
            is WrapResult.Ok -> 0.also { output.line("Claude Code: $choice") }
            is WrapResult.Refused -> 1.also { output.line(result.reason) }
        }
    }

    private fun choose(paths: List<Path>): Path? {
        val labels = paths.map { Choice(it.toString()) }
        val index = prompt.choose("Choose Claude Code (or run splice claude use <path>)", labels)
        return index?.let(paths::get)
    }
}
