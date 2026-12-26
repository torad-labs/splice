// Offline CLI verb `splice plugin`: installs, retires, inspects, and displays the bundled Splice Claude Code plugin
// (`splice@skills-dir`) and standalone agent skills without contacting a running daemon.
package splice.launch.plugin

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.command.VerbExit
import java.nio.file.Path

public const val PLUGIN_USAGE: String = "install [--dir <path>] | uninstall [--dir <path>] | status | show [skill]"

public class PluginCommand(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
) {
    private val plugin = SplicePlugin()

    public fun run(args: List<String>): Int {
        val tail = args.drop(1)
        val result = when (args.firstOrNull()) {
            "install" -> install(tail)
            "uninstall" -> uninstall(tail)
            "status" -> status(tail)
            "show" -> show(tail)
            else -> null
        }
        if (result == null) err.line("usage: splice plugin $PLUGIN_USAGE")
        return result ?: VerbExit.BAD_USAGE
    }

    private fun install(args: List<String>): Int? {
        val custom = parseDir(args) ?: return null
        val outcomes = if (custom.isEmpty()) {
            plugin.layDefaults(env).all()
        } else {
            val target = resolveDir(custom) ?: return VerbExit.BAD_USAGE
            listOf(plugin.layPlugin(target))
        }
        val failed = reportLay(outcomes)
        if (!failed) out.line(RELOAD_HINT)
        return if (failed) VerbExit.REFUSED else VerbExit.DONE
    }

    private fun uninstall(args: List<String>): Int? {
        val custom = parseDir(args) ?: return null
        val outcomes = if (custom.isEmpty()) {
            plugin.retireDefaults(env).all()
        } else {
            val target = resolveDir(custom) ?: return VerbExit.BAD_USAGE
            listOf(plugin.retirePlugin(target))
        }
        return if (reportRetire(outcomes)) VerbExit.REFUSED else VerbExit.DONE
    }

    private fun status(args: List<String>): Int? {
        if (args.isNotEmpty()) return null
        out.line("Bundled skills: ${plugin.skillNames().joinToString(", ")}")
        var failed = false
        plugin.statusDefaults(env).forEach { target ->
            val word = when (val state = target.state) {
                PluginTargetState.Installed -> "installed"
                PluginTargetState.Outdated -> "outdated"
                PluginTargetState.NotInstalled -> "not installed"
                PluginTargetState.UserOwned -> "user-owned"
                is PluginTargetState.Error -> {
                    failed = true
                    "error (${state.why})"
                }
            }
            out.line("${target.label}: $word (${target.dir})")
        }
        return if (failed) VerbExit.REFUSED else VerbExit.DONE
    }

    private fun show(args: List<String>): Int? = when (args.size) {
        0 -> {
            out.line("Bundled skills: ${plugin.skillNames().joinToString(", ")}")
            out.line("Run 'splice plugin show <skill>' to print a skill.")
            VerbExit.DONE
        }
        1 -> {
            val name = args.first()
            val text = plugin.readSkill(name)
            if (text == null) {
                err.line(
                    "splice plugin show: unknown skill '$name' (available: ${plugin.skillNames().joinToString(", ")})",
                )
                VerbExit.BAD_USAGE
            } else {
                out.line(text.trimEnd('\n'))
                VerbExit.DONE
            }
        }
        else -> null
    }

    private fun reportLay(outcomes: List<PluginLayResult>): Boolean {
        var failed = false
        outcomes.forEach { outcome ->
            when (outcome) {
                is PluginLayResult.Written -> out.line("Installed Splice plugin files at ${outcome.dir}")
                is PluginLayResult.Current -> out.line("Splice plugin files already up to date at ${outcome.dir}")
                is PluginLayResult.SkippedUserOwned ->
                    out.line("Skipped ${outcome.dir}: existing files are not managed by Splice")
                is PluginLayResult.Failed -> {
                    failed = true
                    err.line("splice plugin: failed to install at ${outcome.dir}: ${outcome.why}")
                }
            }
        }
        return failed
    }

    private fun reportRetire(outcomes: List<PluginRetireResult>): Boolean {
        var failed = false
        outcomes.forEach { outcome ->
            when (outcome) {
                is PluginRetireResult.Removed -> out.line("Removed Splice plugin files from ${outcome.dir}")
                is PluginRetireResult.Absent -> out.line("No Splice plugin files installed at ${outcome.dir}")
                is PluginRetireResult.SkippedUserOwned ->
                    out.line("Skipped ${outcome.dir}: existing files are not managed by Splice")
                is PluginRetireResult.Failed -> {
                    failed = true
                    err.line("splice plugin: failed to remove from ${outcome.dir}: ${outcome.why}")
                }
            }
        }
        return failed
    }

    private fun parseDir(args: List<String>): String? = when {
        args.isEmpty() -> ""
        args.size == 1 && args.first().startsWith("$DIR_FLAG=") ->
            args.first().removePrefix("$DIR_FLAG=").takeIf { it.isNotBlank() }
        args.size == 2 && args.first() == DIR_FLAG ->
            args[1].takeIf { it.isNotBlank() && !it.startsWith('-') }
        else -> null
    }

    private fun resolveDir(raw: String): Path? {
        val parsed = Cancellables.runCatchingBestEffort { plugin.customPluginDir(Path.of(raw)) }
            .onFailure { HandledFailures.record("cli.plugin.resolve_dir", it) }
            .getOrNull()
        if (parsed == null) err.line("splice plugin: invalid --dir path")
        return parsed
    }
}

private const val DIR_FLAG = "--dir"
private const val RELOAD_HINT =
    "In Claude Code, run /reload-plugins or start a new session to load splice@skills-dir."
