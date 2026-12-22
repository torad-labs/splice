// NEW: LAN share (docs/specs/lan-share.md). The restart `splice share` and `splice remote` take once they changed
// splice.toml, which the daemon reads only at its start: the share listener opens with it, and the commands another
// machine serves are the ones it read then. A running daemon restarts once; one that is down follows the file when it
// starts, and is said to.
package splice.share.command

import splice.core.terminal.CYAN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonProbe
import splice.daemonclient.DaemonSettings
import splice.daemonclient.HealthProbe

/** Restarts the daemon onto the splice.toml on disk; false when it did not come back. */
public fun interface ShareDaemonRestart {
    public operator fun invoke(): Boolean
}

internal class ShareRestart(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val env: EnvReader,
    private val verb: String,
    private val restart: ShareDaemonRestart,
) {
    private val settings = DaemonSettings(err)

    /** Whether the daemon of [topology] answers now. */
    fun up(topology: Topology): Boolean = DaemonHealth().daemonUp(settings.controlPort(topology, env))

    /** Whether the daemon follows [topology], now or at its start; false, said, when its restart failed. */
    fun followed(topology: Topology): Boolean {
        if (!running(topology)) {
            out.line("  splice is not running here; it follows this when it starts (${CYAN}splice start$RESET)")
            return true
        }
        if (restart()) return true
        err.line("$verb: the restart failed; run ${CYAN}splice restart$RESET")
        return false
    }

    /** Whether a daemon holds [topology]'s control port: anything but nothing listening there. A daemon too busy to
     *  answer /health in the probe's window is still running, and keeps the file it read until it restarts; taken for
     *  none, a busy laptop's `remote add` said it was not running and left it serving without the new command. */
    private fun running(topology: Topology): Boolean =
        DaemonProbe.healthProbe(settings.controlPort(topology, env)) != HealthProbe.Down
}
