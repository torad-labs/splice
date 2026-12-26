// NEW: 0.8.0. What a left-out line must not loosen. Leaving a setting out gives it its default, and for some that is
// the wrong way round: a mistyped `mcp_share = "false"` would share MCP servers between sessions, and a mistyped
// retention line would delete history older than the default. So a switch nobody can read is off, and while anything at
// all is left out, a limit the file does not set keeps everything: a misspelled name cannot be told from any other
// unknown setting. The disk this takes stops growing once the line is fixed.
package splice.topology

import splice.core.config.Knob
import splice.core.config.KnobKind
import splice.core.config.knobsByKey
import splice.core.topology.DaemonConfig
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

public class HeldBack(private val topology: Topology) {
    /** The settings left out, by path. */
    private val leftOut = topology.off.filter { it.setting }.map { it.part }.toSet()

    /** What a start runs: the topology with every switch and limit that was left out on its safe side. */
    public fun topology(): Topology = if (topology.off.isEmpty()) {
        topology
    } else {
        topology.copy(
            defaults = KEPT_LONG + topology.defaults + switches("defaults"),
            daemon = daemon(),
            providers = topology.providers.mapValues { (key, provider) -> provider(key, provider) },
            heads = topology.heads.mapValues { (key, head) -> head(key, head) },
        )
    }

    /** `[daemon]` with each switch that was left out off. Whoever reads the file again while the daemon runs reads it
     *  through here, as the start did. */
    public fun daemon(): DaemonConfig {
        val daemon = topology.daemon
        val hosting = held("mcp_hosting", daemon.mcpHosting)
        return daemon.copy(
            replayReasoning = held("replay_reasoning", daemon.replayReasoning),
            mirrorReasoning = held("mirror_reasoning", daemon.mirrorReasoning),
            // The servers it kept out of hosting are not known, so none is hosted.
            mcpHosting = if (left("mcp_hosting_exclude")) false else hosting,
            mcpShare = held("mcp_share", daemon.mcpShare),
            autoUpdate = held("auto_update", daemon.autoUpdate),
            refreshPrices = held("refresh_prices", daemon.refreshPrices),
            antigravity = held("antigravity", daemon.antigravity),
            clientScripts = held("client_scripts", daemon.clientScripts),
        )
    }

    private fun left(key: String): Boolean = "daemon.$key" in leftOut

    private fun held(key: String, value: Boolean?): Boolean? = if (left(key)) false else value

    /** A route's own trace days win over the ones above it, so a left-out line of its overrides may be the longer
     *  one. */
    private fun route(overrides: Map<String, String>, table: String): Map<String, String> {
        val days = if (leftOut.any { it.startsWith("$table.") }) mapOf(TRACE_DAYS to HUNDRED_YEARS) else emptyMap()
        return days + overrides + switches(table)
    }

    private fun head(key: String, head: HeadConfig): HeadConfig =
        head.copy(overrides = route(head.overrides, "heads.$key.overrides"))

    /** A provider also takes the trace switch of a head that is off, which may have turned it off for both. */
    private fun provider(key: String, provider: ProviderConfig): ProviderConfig {
        val untraced = topology.offHeads.any { it.runsOn == key }
        val trace = if (untraced) mapOf(Knob.TRACE.key to HELD_OFF) else emptyMap()
        return provider.copy(overrides = trace + route(provider.overrides, "providers.$key.overrides"))
    }

    /** Every on-or-off setting of [table] that was left out, off. */
    private fun switches(table: String): Map<String, String> = leftOut
        .filter { it.startsWith("$table.") }
        .map { it.removePrefix("$table.") }
        .map { if (it == "perf_collection_enabled") Knob.PERF_COLLECTION_ENABLED.key else it }
        .filter { knobsByKey[it]?.kind == KnobKind.BOOL }
        .associateWith { HELD_OFF }
}

private const val HELD_OFF = "false"
private const val HUNDRED_YEARS = "36500"
private val TRACE_DAYS = Knob.TRACE_RETENTION_DAYS.key

/** The limits that delete what they do not keep. Traces follow the history window where the file sets no days for
 *  them. */
private val KEPT_LONG = mapOf(
    Knob.HISTORY_RETENTION_DAYS.key to "forever",
    Knob.ACTIVITY_RETENTION_DAYS.key to HUNDRED_YEARS,
    Knob.TRANSCRIPT_COPY_DAYS.key to HUNDRED_YEARS,
)
