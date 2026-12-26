// Best-effort install and uninstall hooks for the bundled Splice plugin (`splice install`, `splice uninstall`).
package splice.launch.plugin

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader

public class PluginInstallWiring(private val output: TerminalOutput) {
    public fun lay(env: EnvReader) {
        SplicePlugin().layDefaults(env).all().forEach { result ->
            when (result) {
                is PluginLayResult.Written -> output.line("splice: installed Splice plugin files at ${result.dir}")
                is PluginLayResult.Failed ->
                    output.line("splice: could not install Splice plugin files at ${result.dir}: ${result.why}")
                is PluginLayResult.Current, is PluginLayResult.SkippedUserOwned -> Unit
            }
        }
    }

    public fun retire(env: EnvReader) {
        SplicePlugin().retireDefaults(env).all().forEach { result ->
            when (result) {
                is PluginRetireResult.Removed -> output.line("splice: removed Splice plugin files from ${result.dir}")
                is PluginRetireResult.Failed ->
                    output.line("splice: failed to remove Splice plugin files from ${result.dir}: ${result.why}")
                is PluginRetireResult.Absent, is PluginRetireResult.SkippedUserOwned -> Unit
            }
        }
    }
}
