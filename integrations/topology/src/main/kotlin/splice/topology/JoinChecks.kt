// NEW: what a start leaves out of `[join.<name>]`, the gateways this machine joined: an address that names no server,
// a name that can't be one, and a name or an address another part of the file already has. Each is said by key path
// beside every other finding, never repaired.
package splice.topology

import splice.core.topology.JoinConfig
import splice.core.topology.RemoteAddresses
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding

internal class JoinChecks(private val topology: Topology) {
    private val gatewayName = Regex(GATEWAY_NAME_PATTERN)

    fun findings(): List<TopologyFinding> = topology.join.flatMap { (name, join) ->
        listOfNotNull(
            TopologyFinding("join.$name", GATEWAY_NAME_RULE)
                .takeUnless { gatewayName.matches(name) },
            RemoteAddresses.serverRefusal(join.url)
                ?.let { TopologyFinding("join.$name.url", "$it; write the address `splice join` was given") },
        )
    }

    /** A gateway whose name a provider here has, or whose address an earlier table already joined. */
    fun conflicts(): List<TopologyFinding> {
        val first = topology.join.entries.groupBy { address(it.value) }.mapValues { (_, same) -> same.first().key }
        return topology.join.mapNotNull { (name, join) ->
            val earlier = first.getValue(address(join))
            val why = when {
                topology.declaresProvider(name) -> "a provider here has this name; give the gateway another one"
                earlier != name -> "this gateway is already joined as $earlier; remove one of the two tables"
                else -> null
            }
            why?.let { TopologyFinding("join.$name", it) }
        }
    }

    private fun address(join: JoinConfig): String = join.url.trim().trimEnd('/').lowercase()
}

private const val GATEWAY_NAME_RULE = "a gateway's name is 1 to 63 of a-z, 0-9 or -, and starts with no -; rename it"

/** What a joined gateway may be called: the shape of a host's own name, so it reads as one in `<model>@<gateway>`. */
public const val GATEWAY_NAME_PATTERN: String = "^[a-z0-9][a-z0-9-]{0,62}$"
