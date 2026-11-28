// Best-effort install and uninstall hooks for the bundled Splice plugin (`splice install --all`, `uninstall --all`).
package splice.app.plugin

import splice.app.ALL_OF_SPLICE
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader

internal class PluginInstallWiring(private val output: TerminalOutput) {
    fun lay(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
        SplicePlugin().layDefaults(env).all().forEach { result ->
            when (result) {
                is PluginLayResult.Written -> output.line("splice: installed Splice plugin files at ${result.dir}")
                is PluginLayResult.Failed ->
                    output.line("splice: could not install Splice plugin files at ${result.dir}: ${result.why}")
                is PluginLayResult.Current, is PluginLayResult.SkippedUserOwned -> Unit
            }
        }
    }

    fun retire(target: String?, env: EnvReader) {
        if (target != null && target != ALL_OF_SPLICE) return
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
