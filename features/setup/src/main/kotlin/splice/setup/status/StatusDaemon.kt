// What `splice status` says of the daemon from one /health probe: its line beside the wordmark, and why the gateway's
// lineup can't be read. Only this version's daemon is read further; the other cases each name what to do about them.
package splice.setup.status

import splice.core.GATEWAY_VERSION
import splice.core.terminal.CliPalette
import splice.daemonclient.HealthProbe

internal class StatusDaemon(private val probe: HealthProbe, private val port: Int) {
    private val running: String? = (probe as? HealthProbe.Up)?.view?.version

    /** This version's daemon answered. */
    val up: Boolean = running == GATEWAY_VERSION

    fun line(palette: CliPalette): String = when (probe) {
        HealthProbe.Down ->
            palette.paint(palette.strain, "daemon stopped") + palette.paint(palette.quiet, " (starts on first launch)")
        is HealthProbe.Slow -> palette.paint(palette.strain, "daemon on $port is slow to answer")
        is HealthProbe.Odd -> palette.paint(palette.strain, NOT_SPLICE + port)
        is HealthProbe.Up -> when (running) {
            null -> palette.paint(palette.strain, NOT_SPLICE + port)
            GATEWAY_VERSION -> palette.paint(palette.live, "daemon running on $port")
            else -> palette.paint(palette.strain, "daemon running $running on $port")
        }
    }

    /** Why what the gateway serves is unknown while the daemon is not [up]; [launch] is the command that starts one. */
    fun unread(launch: String): String = when (probe) {
        HealthProbe.Down -> "the daemon is not running; `$launch` starts it"
        is HealthProbe.Slow ->
            "the daemon gave no answer within ${probe.waitedMs}ms; run `splice status` again, or `splice logs`"
        is HealthProbe.Odd -> "what listens on $port is not splice's daemon (${probe.detail})"
        is HealthProbe.Up -> if (running == null) {
            "what listens on $port is not splice's daemon (its /health names no version)"
        } else {
            "the daemon still runs splice $running; `splice restart` moves it to $GATEWAY_VERSION"
        }
    }
}

private const val NOT_SPLICE = "something other than splice's daemon answers on "
