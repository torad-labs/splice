// NEW: v0.4.0 FEATURES.md §11 — the lines `splice status` prints beyond the provider table: the jar it runs
// (DR-86: unreadable says so) and, for a provider holding more than one account, which one it is on.
// Split from StatusCommand.kt (concentration, 2026-09-13).
package splice.app.cli.status

import splice.app.cli.AdminSupport
import splice.core.terminal.BOLD
import splice.core.terminal.RESET
import splice.core.terminal.YELLOW
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.gateway.GatewayLineup
import splice.diagnostics.doctor.AccountPoolsRead
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.diagnostics.doctor.accounts.AccountPoolText

internal class StatusExtras(private val accountPools: AccountPoolRead) {
    private val accountText = AccountPoolText()

    /** v0.4.0 (FEATURES.md §11): a provider holding more than one account says which one it is on; a projection this
     *  process could not read says so rather than passing for "one account". Each line names the provider of [lineup]
     *  whose books the pool is kept in (Nov 30, 2026); a pool no provider of the lineup claims is not said. */
    fun printAccounts(port: Int, envReader: EnvReader, lineup: GatewayLineup) {
        when (val read = accountPools(port, envReader)) {
            is AccountPoolsRead.Unread -> println(
                "  accounts  ${YELLOW}not readable$RESET: ${read.reason}" + read.fix?.let { " (fix: $it)" }.orEmpty(),
            )
            is AccountPoolsRead.Read -> {
                val lines = lineup.providers.mapNotNull { provider ->
                    val key = listOfNotNull(provider.key, provider.booksKey).firstOrNull(read.pools::containsKey)
                        ?: return@mapNotNull null
                    val view = read.pools.getValue(key)
                    val text = accountText.summary(view, read.accountNames[key].orEmpty())
                    "  accounts  $BOLD${provider.key}$RESET $text"
                }
                if (lines.isNotEmpty()) {
                    println()
                    lines.forEach(::println)
                }
            }
        }
    }

    /** The harness (docs/specs/harness.md, decision 1): each declared capability on a line of its own, with the
     *  providers whose gateway sessions it is on for (`off` when none) and its worker. A session through the gateway
     *  runs on its provider's key, so a capability is on for it when that key is among the capability's (Nov 30,
     *  2026). None declared prints nothing, and no blank line either. */
    fun printCapabilities(topology: Topology) {
        if (topology.capabilities.isEmpty()) return
        println()
        val width = topology.capabilities.maxOf { it.name.length }
        topology.capabilities.forEach { c ->
            val providers = topology.providers.keys.filter(c::onFor)
            val on = if (providers.isEmpty()) "off" else "on ${providers.joinToString(", ")}"
            println("  capability  $BOLD${c.name.padEnd(width)}$RESET  $on  ${c.work.worker.describe()}")
        }
    }

    /** DR-86: the status table is a reporter — a jar it cannot stat must say so, not render as
     *  installed (the doctor jarCheck twin). Internal for the permanent arm (codex redo). */
    fun jarLine(): String {
        val jar = AdminSupport.selfJar() ?: return "not installed; run: splice install"
        val failure = AdminSupport.jarAccessFailure(jar)
            ?: return jar.toString()
        return "$jar is unreadable (${SafeFailureText.render(failure)}); fix access to it"
    }
}
