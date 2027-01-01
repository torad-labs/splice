// NEW: LAYOUT-01 — the verb app composes, `splice add` over AddCommand. It keeps its test seam (the checks' network)
// internal; app supplies only the terminal and the ports in AddSeams.
package splice.onboarding

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader

/** `splice add <profile>`. [output] takes every line the verb prints; [errors] only what resolving the
 *  control port says about a splice.toml that does not load. */
public class AddVerb(
    output: TerminalOutput,
    errors: TerminalOutput,
    ports: AddPorts,
    localRows: LocalRuntimeRows = LocalRuntimeRows { _, _, _ -> LocalRowsAnswer() },
) {
    private val command = AddCommand(output, errors, AddChecks(output, localRows = localRows), ports)

    /** True when the head was saved and is reachable as printed; false leaves splice.toml unchanged
     *  or names the restart that is still owed. */
    public suspend fun add(args: List<String>, env: EnvReader): Boolean = command.add(args, env)

    /** Setup owns the restart and checkup after all selected profiles have been saved. */
    public suspend fun saveProfile(args: List<String>, env: EnvReader): Boolean = command.saveProfile(args, env) != null
}
