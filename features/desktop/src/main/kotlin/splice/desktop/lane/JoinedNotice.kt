// NEW: what a launch says of the gateways this machine joined. Each is asked as the session starts whether it answers and
// still takes the key, so a person whose models come from another machine reads why they will fail before the first turn
// does. The session starts all the same: the models of this machine, and of every other gateway, still run.
package splice.desktop.lane

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.topology.Topology
import splice.launch.recipe.DoorLaunchSpec
import splice.share.server.JoinedGateways
import splice.share.server.ServerLogins
import java.nio.file.Path

internal class JoinedNotice(
    private val topology: Topology,
    logins: Path,
    private val io: CoroutineDispatcher,
) {
    private val gateways = JoinedGateways(ServerLogins(logins))

    /** [spec] saying each joined gateway that can't be used now, by name and with why, after what it says already. */
    suspend fun on(spec: DoorLaunchSpec?): DoorLaunchSpec? {
        if (spec == null || topology.join.isEmpty()) return spec
        val refused = withContext(io) { gateways.readings(topology) }.filter { it.refusal != null }
        if (refused.isEmpty()) return spec
        return spec.copy(notice = (listOfNotNull(spec.notice) + refused.map { it.said() }).joinToString("\n"))
    }
}
