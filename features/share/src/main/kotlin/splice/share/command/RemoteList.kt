// LAN share (docs/specs/door-network.md). The bare `splice remote`: each command this machine runs on another
// machine, its address, a context window pinned on this laptop (docs/specs/server-mode.md, F7), and whether its server
// offers and runs it now. A door remote is said ready by asking the door, never `GET /`; an entry left from the
// per-command days is told the door's add that replaces it.
package splice.share.command

import splice.core.server.RemoteAnswer
import splice.core.server.ShareInfo
import splice.core.terminal.CYAN
import splice.core.terminal.DIM
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.RemoteAddress
import splice.core.topology.RemoteAddressRead
import splice.core.topology.RemoteAddresses
import splice.daemonclient.command.VerbExit
import splice.share.server.ShareDirectory
import splice.share.server.SharedDoorLaunch
internal class RemoteList(
    private val out: TerminalOutput,
    private val file: ShareTopologyFile,
    private val directory: ShareDirectory,
) {
    private val offers = RemoteOffers()

    suspend fun list(): Int {
        val topology = file.loaded() ?: return VerbExit.REFUSED
        if (topology.remote.isEmpty()) {
            out.line("no command here runs on another machine.")
            out.line("  on the machine with the logins: ${CYAN}splice share on$RESET, which prints its door's add")
            out.line("  then here: ${CYAN}splice remote add <address> --as claude-remote$RESET")
            return VerbExit.DONE
        }
        val doors = mutableMapOf<String, RemoteAnswer<SharedDoorLaunch>>()
        val infos = mutableMapOf<String, RemoteAnswer<ShareInfo>>()
        topology.remote.forEach { (command, remote) ->
            if (command == CLAUDE_SPLICE_COMMAND) {
                out.line("  $command  conflicts with the local launcher. Re-add the remote with --as claude-remote.")
                return@forEach
            }
            val state = when (val read = RemoteAddresses.read(remote.url)) {
                is RemoteAddressRead.Refused -> "not an address it can run on: ${read.why}"
                is RemoteAddressRead.Read -> {
                    val server = read.address.server
                    if (read.address.head == DOOR_SEGMENT) {
                        doorState(doors.getOrPut(server) { directory.door(server) })
                    } else {
                        leftoverState(read.address, infos.getOrPut(server) { directory.read(server) })
                    }
                }
            }
            val window = remote.window?.let { "  window $it, pinned here" }.orEmpty()
            out.line("  ${command.padEnd(COMMAND_PAD)} ${remote.url}$window  $DIM$state$RESET")
        }
        return VerbExit.DONE
    }

    /** Whether the door answers now, as its launch [read] says. */
    private fun doorState(read: RemoteAnswer<SharedDoorLaunch>): String = when (read) {
        is RemoteAnswer.Refused -> read.why
        is RemoteAnswer.Had -> if (read.value.rows.isEmpty()) {
            "no models available on ${read.value.machine}"
        } else {
            "ready on ${read.value.machine}'s door, ${read.value.rows.size} models"
        }
    }

    /** What a command's own address [address] gets now: whether the machine that offers it, as a team's server does,
     *  runs it with what the address asks for; or that a machine no longer shares it on its own, and the add that puts
     *  this machine on the machine's door. */
    private fun leftoverState(address: RemoteAddress, read: RemoteAnswer<ShareInfo>): String {
        val info = when (read) {
            is RemoteAnswer.Refused -> return read.why
            is RemoteAnswer.Had -> read.value
        }
        val offer = offers.named(info, address.head)
        if (offer != null) {
            val ready = "ready on ${info.machine}, ${offer.models.size} models"
            return offers.lacking(info.machine, offer, address)
                ?: ready.takeIf { offer.running } ?: "${offer.command} is not running on ${info.machine} now"
        }
        return "${info.machine} no longer shares ${address.head} on its own; on another machine, run: " +
            "splice remote add ${address.server} --as claude-remote"
    }
}
