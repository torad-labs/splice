// NEW: LAN share (docs/specs/lan-share.md) and server mode (docs/specs/server-mode.md, F7). The rules that
// `splice remote add` and `splice remote refresh` share, moved out of RemoteAdd when refresh came to link the commands
// a server starts offering as add links them: whether a name is free for a command another machine serves, how an
// address names a server alone, the commands a team server's profile lists as entries at `<server>/<command>`, and
// how a refusal is said.
package splice.share.command

import splice.core.server.RemoteAnswer
import splice.core.server.ServerProfile
import splice.core.terminal.CYAN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.RemoteConfig
import splice.core.topology.Topology
import splice.share.client.ShareAddress

internal class RemoteNames(
    private val err: TerminalOutput,
    /** The first LAN-share build's relays, which an address under one's name replaces. */
    private val relays: FirstBuildRelays,
    private val runsShim: ShimLinked,
) {
    // A name a command link can take: a bare file name, as a head's key is.
    private val commandName = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    // splice's own command. `claude` may name another machine's command once `claude` is wrapped: the wrapped `claude`
    // launches there, and its link stays Claude Code's (Topology.remoteLinks).
    private val reserved = setOf("splice", CLAUDE_SPLICE_COMMAND)
    private val addresses = ShareAddress()

    fun conflict(command: String?): String? = command?.takeIf { it in reserved }?.let {
        "'$it' is reserved for the local launcher. Choose another name, e.g. --as claude-remote"
    }

    /** The [entries] whose names are free in [topology]; each one that is not is said, with why. */
    fun free(topology: Topology, entries: Map<String, RemoteConfig>): Free {
        val refusals = entries.mapNotNull { (command, remote) ->
            taken(topology, command, remote)?.let { command to it }
        }.toMap()
        refusals.values.forEach { err.line("$REMOTE_VERB: $it") }
        return Free(entries - refusals.keys, complete = refusals.isEmpty())
    }

    /** The commands the profile [read] at [server] lists, each at `<server>/<command>`, with whose key asked and the
     *  telemetry relay it names; null, said, when the server refused the key. */
    fun profiled(server: String, read: RemoteAnswer<ServerProfile>): ServerOffer? = when (read) {
        is RemoteAnswer.Refused -> refused(read.why)
        is RemoteAnswer.Had -> ServerOffer(
            read.value.key.person,
            read.value.commands.associate { it.command to at(server, it.command) },
            read.value.telemetry?.otlp,
        )
    }

    /** [command] as [server] serves it, at `<server>/<command>`. */
    fun at(server: String, command: String): RemoteConfig = RemoteConfig("$server/$command")

    /** [why] said as `splice remote`'s refusal; null, for the verb that refused to return. */
    fun <T> refused(why: String): T? {
        err.line("$REMOTE_VERB: $why")
        return null
    }

    /** Why [command] can't be kept for [remote] here, or null when it can. The same address under the same name is
     *  kept again, which links it anew. */
    private fun taken(topology: Topology, command: String, remote: RemoteConfig): String? {
        val elsewhere = "add this one under another name with $CYAN--as <command>$RESET"
        val held = topology.remote[command]
        return when {
            command in reserved -> conflict(command)
            !commandName.matches(command) -> "${quoted(command)} can't be a command's name; $elsewhere"
            command == CLAUDE_COMMAND && !runsShim(command) ->
                "plain claude uses your personal login. Keep it unchanged and add the remote " +
                    "with $CYAN--as claude-remote$RESET (or another free name)"
            held?.url == remote.url -> null
            held != null -> "${quoted(command)} already runs on ${held.url}; $elsewhere, or take that one out first " +
                "with ${CYAN}splice remote remove $command$RESET"
            relays.runsHere(topology, command) ->
                "${quoted(command)} is already a command here; $elsewhere"
            else -> null
        }
    }

    /** [server] on the share port where it names none over http (ShareAddress). */
    fun onSharePort(server: String): String = addresses.onSharePort(server)

    /** [text] as an address, over http where it names no scheme (ShareAddress). */
    fun address(text: String): String = addresses.address(text)

    /** [address] when it names a server and nothing after it; null otherwise (ShareAddress). */
    fun serverOnly(address: String): String? = addresses.serverOnly(address)

    private fun quoted(command: String): String = "'$command'"
}

/** What a filter of names left: the [entries] it kept, and whether it kept every one ([complete]). */
internal data class Free(val entries: Map<String, RemoteConfig>, val complete: Boolean)

/** What a team server's profile offers the [person] whose key asked: its commands as [entries], by command, and the
 *  [telemetry] relay it names, or null when it relays none (F8). */
internal data class ServerOffer(
    val person: String,
    val entries: Map<String, RemoteConfig>,
    val telemetry: String? = null,
) {
    val commands: List<String> get() = entries.keys.toList()

    /** The one line that tells the person where Claude Code's telemetry from [server]'s commands goes now: to the
     *  [telemetry] relay, or nowhere once the server names none. `remote add` and `remote refresh` both say it. */
    fun relayLine(server: String): String {
        val now = telemetry?.let { "goes to $it" } ?: "is no longer relayed"
        return "Claude Code's telemetry from $server's commands $now, from their next launch"
    }
}
