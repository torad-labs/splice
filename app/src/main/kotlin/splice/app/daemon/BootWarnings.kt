// NEW: 0.8.0: each part of splice.toml this start left out (Topology.off) is a line of daemon.log.
// upgrade-compat (Nov 23, 2026). What boot serves past (ConfigRead.Ready.warnings): a value a 0.6.4 splice.toml left
// on a head that its provider should hold for the gateway, which the gateway serves from the head meanwhile, and a
// retired or misplaced setting splice no longer reads. Each is said in daemon.log once the logger exists, with the verb
// that offers its fix, and a setting splice itself saved in its state folder is cleared here, after a copy, under the
// daemon lock (SavedSettingsPrune): splice's own file never keeps its daemon from starting.
package splice.app.daemon

import splice.core.topology.SwitchedOff
import splice.core.topology.TopologyFinding
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import splice.topology.SavedSettingsPrune
import splice.topology.TopologyLoader

internal class BootWarnings(private val log: LogSink) {
    /** What this start left out, then what it serves past. */
    fun say(loaded: TopologyLoader.LoadedTopology, statePaths: StatePaths) {
        off(loaded.topology.off)
        warnings(loaded.warnings, statePaths)
    }

    private fun off(parts: List<SwitchedOff>) {
        if (parts.isEmpty()) return
        parts.forEach { log("[config] OFF: ${it.text()}\n") }
        log("[config] everything else runs. Fix it with `splice check-config --fix`, then `splice restart`\n")
    }

    private fun warnings(warnings: List<TopologyFinding>, statePaths: StatePaths) {
        if (warnings.isEmpty()) return
        warnings.forEach { log("[config] warning: ${it.text()}\n") }
        log("[config] splice serves past ${warnings.size} warning(s); `splice check-config --fix` offers each fix\n")
        SavedSettingsPrune(statePaths.configBackupsDir).prune(warnings).forEach { log(it) }
    }
}
