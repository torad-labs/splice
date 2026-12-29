// NEW: `splice install/uninstall` (P5-CLI) facade. Bodies live in InstallLinker / UninstallCommand /
// InstallHeads / InstallLayout so this file is not billed as a god object (concentration HIGH,
// 2026-08-19). A launch slice since LAYOUT-01: the wrappers it links are how a head's command
// reaches the launch shim. `init` stayed in app (it writes the starter topology, which is app's
// wiring), and the shim-marker reads are InstallShim's own public surface.
package splice.launch.install

import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.util.EnvReader
import splice.terminal.ConfirmPrompt
import splice.terminal.ConsoleConfirm

// The targets that name the whole install: none, or `--all`.
private val WHOLE_INSTALL = setOf(null, "--all")

/** The `install` / `uninstall` verbs as one cohesive unit of behavior (Kotlin style law,
 *  2026-08-15: main sources carry no top-level functions) — they share the wrapper-symlink and
 *  launch-shim path resolution. [output] carries the operator's lines, [errors] the refusals. */
public class InstallCommand(private val output: TerminalOutput, errors: TerminalOutput) {

    private val heads = InstallHeads(output)
    private val linker = InstallLinker(output, heads = heads)
    private val uninstaller = UninstallCommand(output, errors, heads = heads)

    /** Refuse a broken installation before fetching any companion runtime. */
    public fun missingShim(env: EnvReader): String? = linker.missingShim(env)

    /** The wrappers [headArg] names; for the whole install (`--all` or none) also the Antigravity shim install.sh lays
     *  (GeminiShim), so an install from before it, or one whose bin folder moved, gets it. A shim that cannot be laid
     *  is said, as install.sh says it, and fails nothing. */
    public fun install(
        headArg: String?,
        env: EnvReader,
        replace: Set<String> = emptySet(),
    ): InstallResult = linker.install(headArg, env, replace).also {
        if (it is InstallResult.Linked && headArg in WHOLE_INSTALL) {
            (GeminiShim(env).lay() as? GeminiShimLaid.Failed)?.let { failed ->
                output.line(
                    "splice: warning: could not lay the Antigravity shim (${failed.why}); " +
                        "Claude Desktop can't run Antigravity models",
                )
            }
        }
    }

    public fun settle(
        result: InstallResult.Linked,
        env: EnvReader,
        ask: ConfirmPrompt = ConsoleConfirm(),
    ): Boolean = linker.settle(result, env, if (env("SPLICE_NONINTERACTIVE") == "1") neverAsk else ask)

    private val neverAsk = ConfirmPrompt { _, default -> default }

    public fun linkShortcut(env: EnvReader): CommandLink =
        missingShim(env)?.let { CommandLink.Failed(it) } ?: linker.link(CLAUDE_SPLICE_COMMAND, env)

    /** Whether [command] was explicitly retired via `splice claude retire`. */
    public fun isCommandRetired(command: String, env: EnvReader): Boolean =
        InstallRetired(output).isCommandRetired(command, env)

    public fun uninstall(headArg: String?, env: EnvReader, keepClaude: Boolean = false): Boolean =
        uninstaller.uninstall(headArg, env, keepClaude)

    /** Takes out the links of [commands], which a saved splice.toml no longer names. `claude` stays Claude Code's. */
    public fun unlink(commands: Collection<String>, env: EnvReader): Boolean =
        uninstaller.unlink(commands - CLAUDE_COMMAND, env)

    /** TRUE when [command]'s link here runs splice's launch shim, so the command asks splice where to run. */
    public fun runsShim(command: String, env: EnvReader): Boolean = linker.runsShim(command, env)
}
