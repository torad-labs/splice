// NEW: macOS parity — the launcher's child writes a non-secret declaration of its parent's exact birth.
package splice.app.cli

import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.LaunchDoors
import splice.core.topology.Topology
import splice.daemonclient.DaemonSettings
import splice.storage.process.LaunchDeclaration
import splice.storage.process.LaunchOwners
import splice.storage.process.LaunchTerminal
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
import java.net.URI

// why: the kind and origin follow the pid, head and base URL.
private const val KIND_AT = 3

// why: the pane and socket follow the pid, head, base URL, kind and origin.
private const val TERMINAL_AT = 5

/** The shim's non-secret declaration, written by a child JVM immediately before its parent execs. */
internal class LaunchOwnerCommand(private val args: List<String>) : Command() {
    override suspend fun run(): Int {
        val (pidText, selector, baseUrl) = args
        val kind = args[KIND_AT]
        val origin = args[KIND_AT + 1]
        // A pane that is not one is no terminal splice may drive: the launch is still recorded, without it.
        val terminal = args.drop(TERMINAL_AT).takeIf { it.size == 2 }
            ?.let { (pane, socket) -> LaunchTerminal(pane, socket) }?.takeIf { it.valid }
        val pid = pidText.toLong()
        if (ProcessHandle.current().parent().map { it.pid() }.orElse(-1L) != pid) return 1
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath())
        // A sign-in names a provider, which no head is: there is no session to own, so nothing is recorded, and the
        // launcher has nothing to warn about. A session that names no head is the failure the launcher reports.
        val head = resolveHead(topology, selector, baseUrl, kind) ?: return if (kind == "session") 1 else 0
        val owners = LaunchOwners(TopologyStatePaths().of(topology).stateDir)
        owners.write(pid, LaunchDeclaration(head, baseUrl, kind, origin, terminal))
        return 0
    }

    private fun resolveHead(topology: Topology, selector: String, baseUrl: String, kind: String): String? {
        if (kind != "session") return topology.resolveHeadKey(selector)
        val doors = LaunchDoors(topology.remote, DaemonSettings(warned).controlPort(topology, environment))
        return onGateway(topology, selector, baseUrl, doors)
            ?: onDoorOrRemote(doors, selector, baseUrl)
            ?: localHead(topology, baseUrl)
    }

    /** head-catalog: the head whose command [command] is, when its launch sends the session to this machine's Splice
     *  gateway, which no head's port answers. `claude` on the gateway is the door's and resolves as it does there. */
    private fun onGateway(topology: Topology, command: String, baseUrl: String, doors: LaunchDoors): String? =
        topology.resolveHeadKey(command).takeIf {
            command != CLAUDE_COMMAND && command != CLAUDE_SPLICE_COMMAND &&
                doors.of(command, baseUrl) != null && doors.remote(command, baseUrl) == null
        }

    /** [command], when [baseUrl] is a door (this machine's, whatever the command, or the one its `[remote.<command>]`
     *  names) or the address its `[remote.<command>]` entry sends its turns to, which is the one its launch planted.
     *  Read by LaunchDoors, the reader the sessions list places the session with, so the two never disagree. */
    private fun onDoorOrRemote(doors: LaunchDoors, command: String, baseUrl: String): String? =
        doors.of(command, baseUrl)?.command ?: command.takeIf { doors.remote(command, baseUrl) != null }

    private fun localHead(topology: Topology, baseUrl: String): String? {
        // A wrapped claude basename need not name a head. The daemon-authored URL does.
        val url = URI.create(baseUrl)
        if (url.host != "127.0.0.1" || url.scheme !in setOf("http", "https")) return null
        return topology.heads.entries.singleOrNull { it.value.port == url.port }?.key
    }
}
