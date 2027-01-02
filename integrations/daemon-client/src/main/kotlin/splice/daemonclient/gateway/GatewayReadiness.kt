package splice.daemonclient.gateway

import splice.core.topology.Topology

/** A configured provider, a reachable daemon and a published model are three different facts.
 *  A saved remote is a terminal command, not evidence of either local or remote availability. */
public class GatewayReadiness(topology: Topology?, lineup: GatewayLineup?) {
    private val served = lineup?.served.orEmpty().filter { it.servedModels > 0 }
    public val terminal: Set<String> = served.filterNot { it.desktopOnly }.map { it.key }.toSet()
    public val remoteOnly: Boolean = topology?.remote?.isNotEmpty() == true && topology.providers.isEmpty()
    public val state: GatewayState = when {
        terminal.isNotEmpty() -> GatewayState.MODELS
        served.isNotEmpty() -> GatewayState.DESKTOP_ONLY
        remoteOnly -> GatewayState.REMOTE
        unconfigured(topology) -> GatewayState.EMPTY
        lineup == null -> GatewayState.UNKNOWN
        else -> GatewayState.BLOCKED
    }

    /** A machine that only joined another's gateway is set up: its models are that gateway's. */
    private fun unconfigured(topology: Topology?): Boolean =
        topology == null || (topology.providers.isEmpty() && topology.heads.isEmpty() && topology.join.isEmpty())
}

/** The next action is advisory, never an instruction to execute automatically or a live inference check. */
public enum class GatewayState(
    public val summary: String,
    public val next: String,
    public val status: String = summary,
) {
    EMPTY("No provider configured yet. Connect a local provider with splice setup.", "splice setup"),
    REMOTE("Remote commands saved. Check their availability with splice remote.", "splice remote"),
    UNKNOWN(
        "Local model availability is unknown. Check the daemon with splice status.",
        "splice status",
        "Local model availability is unknown.",
    ),
    BLOCKED(
        "No local models available. Check the provider details in splice status.",
        "splice status",
        "No local models available.",
    ),
    DESKTOP_ONLY("Models available only in Claude Desktop. Check splice desktop.", "splice desktop"),
    MODELS("Local models available. Use /model to choose one.", "splice launch claude"),
}
