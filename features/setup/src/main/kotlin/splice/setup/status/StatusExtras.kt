// NEW: v0.4.0 FEATURES.md §11 — the lines `splice status` prints beyond the provider table: the jar it runs
// (DR-86: unreadable says so) and, for a provider holding more than one account, which one it is on.
// Split from StatusCommand.kt (concentration, 2026-09-13).
package splice.setup.status

import splice.core.terminal.CliPalette
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonFiles
import splice.daemonclient.gateway.GatewayLineup
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.storage.config.RunningJar

internal class StatusExtras(
    private val accountPools: AccountPoolRead,
    private val out: TerminalOutput,
    private val jar: RunningJar,
) {
    /** v0.4.0 (FEATURES.md §11): a provider holding more than one account says which one it is on; a projection this
     *  process could not read says so rather than passing for "one account". Each line names the provider of [lineup]
     *  whose books the pool is kept in (Nov 30, 2026); a pool no provider of the lineup claims is not said. */
    fun printAccounts(port: Int, envReader: EnvReader, lineup: GatewayLineup, palette: CliPalette) {
        when (val read = accountPools(port, envReader)) {
            is AccountPoolsRead.Unread -> out.line(
                "  accounts  ${palette.paint(palette.strain, "not readable")}: ${read.reason}" +
                    read.fix?.let { " (fix: $it)" }.orEmpty(),
            )
            is AccountPoolsRead.Read -> {
                val lines = lineup.providers.mapNotNull { provider ->
                    val text = read.summary(provider.key) ?: provider.booksKey?.let(read::summary)
                        ?: return@mapNotNull null
                    "  accounts  ${palette.paint(palette.strong, provider.key)} $text"
                }
                if (lines.isNotEmpty()) {
                    out.line("")
                    lines.forEach(out::line)
                }
            }
        }
    }

    /** The harness (docs/specs/harness.md, decision 1): each declared capability on a line of its own, with the
     *  providers whose gateway sessions it is on for (`off` when none) and its worker. A session through the gateway
     *  runs on its provider's key, so a capability is on for it when that key is among the capability's (Nov 30,
     *  2026). None declared prints nothing, and no blank line either. */
    fun printCapabilities(topology: Topology, palette: CliPalette) {
        if (topology.capabilities.isEmpty()) return
        out.line("")
        val width = topology.capabilities.maxOf { it.name.length }
        topology.capabilities.forEach { c ->
            val providers = topology.providers.keys.filter(c::onFor)
            val on = if (providers.isEmpty()) "off" else "on ${providers.joinToString(", ")}"
            val name = palette.paint(palette.strong, c.name.padEnd(width))
            out.line("  capability  $name  $on  ${c.work.worker.describe()}")
        }
    }

    /** DR-86: the status table is a reporter — a jar it cannot stat must say so, not render as
     *  installed (the doctor jarCheck twin). Internal for the permanent arm (codex redo). */
    fun jarLine(): String {
        val running = jar.path() ?: return "not installed; run: splice install"
        val failure = DaemonFiles().accessFailure(running)
            ?: return running.toString()
        return "$running is unreadable (${SafeFailureText.render(failure)}); fix access to it"
    }
}
