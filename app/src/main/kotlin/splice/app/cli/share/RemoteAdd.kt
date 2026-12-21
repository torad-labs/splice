// NEW: LAN share (docs/specs/lan-share.md). `splice remote add`: an address is checked against the server it names
// before anything is kept, so a typo is said now, never found out as a launch that fails or runs on the wrong login.
// A machine that shares splice shares its door and no command of its own (door-network): an address naming the server
// alone links that machine's door as `claude` or the name `--as` gives, and an address naming one of its commands is
// refused with that door's add. A name this machine already runs (a head here, or another address under that name) is
// refused with how to give the new one another: `--as <command>`. A relay the first LAN-share build wrote under that
// name is the one exception: the address replaces it, and its share token leaves keys.toml in the same add. `claude`
// is added only where `claude` is wrapped: an unwrapped `claude` is Claude Code itself, which never asks splice where
// to run, so the address would change nothing.
//
// A team's server (docs/specs/server-mode.md, F7) this laptop holds a key for is asked for its profile instead: every
// command the profile lists is linked, each at `<server>/<command>`, and the laptop keeps the list, so
// `splice remote refresh` later tells the commands the server starts offering from the ones the person took out. It
// keeps the telemetry relay the profile names as well (F8), which those commands' launches send their telemetry to,
// and says in one line where that telemetry goes from their next launch.
//
// door-network (docs/specs/door-network.md): a machine whose door is on its network is added by its name alone. The
// address naming the machine and nothing more (`http://devbox`, the share port taken when it names none) links
// `claude`, or the name `--as` gives, to that machine's door: `[remote.claude] url = "http://devbox:3097/door"`. Its
// commands one by one are left out: the door serves every one of their models, and a machine on an older splice that
// answers no door is refused with what to run on it instead.
package splice.app.cli.share

import splice.core.server.RemoteAnswer
import splice.core.server.ServerProfile
import splice.core.server.ShareInfo
import splice.core.server.ShareOffer
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.RemoteAddress
import splice.core.topology.RemoteAddressRead
import splice.core.topology.RemoteAddresses
import splice.core.topology.RemoteConfig
import splice.core.topology.Topology
import splice.share.server.ServerLogins
import splice.share.server.ServerProfiles
import splice.share.server.ShareDirectory
/** What an add wrote: the file as it now is, the [commands] added, the [machine] they run on, and whether every one
 *  asked for was ([complete]); one that was not is said already. */
internal data class RemoteAdded(
    val topology: Topology,
    val commands: List<String>,
    val machine: String,
    val complete: Boolean,
)

/** The entries an address asks for, by command, and the [machine] that serves them; and the team [server] whose
 *  profile listed them, when one did, as its [profile] offered them (F7, F8). */
private data class Offered(
    val machine: String,
    val entries: Map<String, RemoteConfig>,
    val server: String? = null,
    val profile: ServerOffer? = null,
)

/** Whether a command's link here runs splice's launch shim, so the command asks splice where to run: `claude` does
 *  once it is wrapped (InstallCommand.runsShim). */
internal fun interface ShimLinked {
    operator fun invoke(command: String): Boolean
}

/** What `splice remote` asks the other machine through: a LAN share's directory, a team server's profile, and the
 *  logins that hold this laptop's keys. */
internal data class RemoteAsks(
    val directory: ShareDirectory,
    val profiles: ServerProfiles,
    val logins: ServerLogins,
)

internal class RemoteAdd(
    private val out: TerminalOutput,
    private val file: ShareTopologyFile,
    private val asks: RemoteAsks,
    /** The first LAN-share build's relays, which an address under one's name replaces. */
    private val relays: FirstBuildRelays,
    private val names: RemoteNames,
) {
    /** [text] added, as [name] when given and as the server calls it otherwise; null, said, when nothing was. */
    suspend fun add(text: String, name: String?): RemoteAdded? {
        names.conflict(name)?.let { return names.refused(it) }
        val topology = file.loadedOrStarter() ?: return null
        val address = names.address(text)
        val server = names.serverOnly(address)
        val offered = if (server != null) every(server, name) else one(address, name)
        return offered?.let { kept(topology, it) }
    }

    /** [offered] written into [topology], each entry whose name is free here; one that is not is said. A first-build
     *  relay under an entry's name is replaced by it. */
    private fun kept(topology: Topology, offered: Offered): RemoteAdded? {
        val free = names.free(topology, offered.entries)
        // The same address added again keeps the window the person pinned on it.
        val fresh = free.entries.mapValues { (command, remote) ->
            topology.remote[command]?.takeIf { it.url == remote.url } ?: remote
        }
        val replacing = relays.replacing(topology, fresh.keys)
        val wanted = replacing.topology.let { it.copy(remote = it.remote + fresh) }
        if (fresh.isEmpty() || !file.saved(wanted, topology)) return null
        out.line("added to ${file.path}: ${fresh.keys.joinToString(", ")}")
        relays.replaced(topology, replacing)
        val server = offered.server ?: return RemoteAdded(wanted, fresh.keys.toList(), offered.machine, free.complete)
        val profile = offered.profile
        asks.logins.keepOffered(server, offered.entries.keys.toList(), profile?.telemetry)
        // The person is told where their commands' telemetry goes when it starts (F8).
        if (profile?.telemetry != null) out.line(profile.relayLine(server))
        return RemoteAdded(wanted, fresh.keys.toList(), offered.machine, free.complete)
    }

    /** Every command [server] offers: the ones its profile lists, on a team server this laptop holds a key for; or, on
     *  a machine that shares its door, that door, as `claude` or [name]. */
    private suspend fun every(server: String, name: String?): Offered? {
        val held = asks.profiles.held(server)
        if (held != null) {
            return if (name == null) {
                profiled(server, held)
            } else {
                names.refused("Name one team command to use --as: splice remote add $server/<command> --as $name")
            }
        }
        // A door that is only starting is said, not mistaken for a machine with none.
        return when (val read = door(names.onSharePort(server), name)) {
            is RemoteAnswer.Had -> read.value
            is RemoteAnswer.Refused -> names.refused(read.why)
        }
    }

    /** [server]'s door as [name], or `claude`; refused when [server] answers no door. */
    private suspend fun door(server: String, name: String?): RemoteAnswer<Offered> {
        val entry = mapOf((name ?: CLAUDE_COMMAND) to names.at(server, DOOR_SEGMENT))
        return when (val read = asks.directory.door(server)) {
            is RemoteAnswer.Refused -> read
            is RemoteAnswer.Had -> RemoteAnswer.Had(Offered(read.value.machine, entry))
        }
    }

    /** Every command the profile [read] at [server] lists. */
    private fun profiled(server: String, read: RemoteAnswer<ServerProfile>): Offered? {
        val offer = names.profiled(server, read) ?: return null
        if (offer.entries.isEmpty()) return names.refused("$server serves no command to ${offer.person}")
        return Offered(server, offer.entries, server, offer)
    }

    /** The one command [text] names, once its server has it, with the login and models the address asks for. A machine
     *  that shares its door has no command of its own to add: its door serves every model. */
    private suspend fun one(text: String, name: String?): Offered? {
        val address = when (val read = RemoteAddresses.read(text)) {
            is RemoteAddressRead.Refused ->
                return names.refused("$text is not an address a command can run on: ${read.why}")
            is RemoteAddressRead.Read -> read.address
        }
        return when {
            address.head == DOOR_SEGMENT -> doorAt(address, name)
            asks.profiles.held(address.server) == null -> names.refused(doorOnly(address.server))
            else -> info(address.server)?.let { offered(it, address, RemoteConfig(text), name) }
        }
    }

    /** Why a command's own address on [server] is refused: the machine shares its door alone, and the line that links
     *  that door. */
    private fun doorOnly(server: String): String =
        "$server shares its door, not one command at an address of its own; on another machine, run: " +
            "splice remote add $server --as claude-remote"

    /** The door [address] names, as [name], or refused: a door serves every model of every account, so no login or
     *  model can be asked of it. */
    private suspend fun doorAt(address: RemoteAddress, name: String?): Offered? {
        if (address.auth != null || address.models.isNotEmpty()) {
            val why = "a door address takes no ?auth= or ?models=; it serves every model of every account"
            return names.refused(why)
        }
        return when (val read = door(address.server, name)) {
            is RemoteAnswer.Had -> read.value
            is RemoteAnswer.Refused -> names.refused(read.why)
        }
    }

    /** [remote] under [name], or the command's name on the server, once [info] shows it offers what [address] asks
     *  for. */
    private fun offered(info: ShareInfo, address: RemoteAddress, remote: RemoteConfig, name: String?): Offered? {
        val offer = info.commands.firstOrNull { it.command == address.head }
            ?: info.commands.firstOrNull { it.head == address.head }
            ?: return names.refused(notOffered(info, address.head))
        val why = lacking(info.machine, offer, address)
        return if (why != null) names.refused(why) else Offered(info.machine, mapOf((name ?: offer.command) to remote))
    }

    private suspend fun info(server: String): ShareInfo? = when (val read = asks.directory.read(server)) {
        is RemoteAnswer.Had -> read.value
        is RemoteAnswer.Refused -> names.refused(read.why)
    }

    private fun notOffered(info: ShareInfo, head: String): String {
        val offers = info.commands.joinToString(", ") { it.command }.ifEmpty { "nothing" }
        return "${info.machine} offers no command named '$head'; it offers $offers"
    }

    /** What [offer] on [machine] lacks that [address] asks for: the login `auth=` names, or a model `models=` lists. */
    private fun lacking(machine: String, offer: ShareOffer, address: RemoteAddress): String? {
        val login = address.auth?.takeIf { it !in offer.logins }
        val model = address.models.firstOrNull { it !in offer.models }
        val logins = offer.logins.joinToString(", ").ifEmpty { "one, which an address can't name" }
        return when {
            login != null -> "${offer.command} on $machine has no login named '$login'; it has $logins"
            model != null ->
                "${offer.command} on $machine has no model named '$model'; it has ${offer.models.joinToString(", ")}"
            else -> null
        }
    }
}
