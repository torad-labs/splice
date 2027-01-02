// NEW: the doctor's row for each gateway on another machine this one joined (`[join.<name>]`): whether it answers now
// and still takes the key kept for it. The executable asks them, as it reads the tools (DoctorTools).
package splice.diagnostics.doctor

import splice.core.server.JoinedGatewayReading
import splice.core.topology.Topology
import splice.core.util.EnvReader

/** Every gateway [Topology] joins, asked now under [EnvReader]. */
public fun interface JoinedGatewaysRead {
    public operator fun invoke(topology: Topology, env: EnvReader): List<JoinedGatewayReading>
}

internal class DoctorJoinedChecks(private val read: JoinedGatewaysRead) {
    fun checks(topology: Topology?, env: EnvReader): List<DoctorCheck> =
        topology?.let { read(it, env) }.orEmpty().map { gateway ->
            val name = "gateway ${gateway.name}"
            gateway.refusal?.let { DoctorCheck(name, CheckStatus.WARN, it) }
                ?: DoctorCheck(name, CheckStatus.OK, "${gateway.url} accepts this machine's key")
        }
}
