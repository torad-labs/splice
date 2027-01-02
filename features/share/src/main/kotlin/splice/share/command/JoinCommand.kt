// NEW: `splice join`, another of the owner's machines on the gateway that holds the logins. The gateway's machine issues
// the key (`splice server key create --person <owner> --device <name>`), and here
// `splice join <address> --key-stdin` reads it, asks the gateway whether it takes it, and only then writes: one
// `[join.<name>]` table naming the address, and the key in the owner-only file `splice login <server>` keeps its own in.
// `--leave` takes both out. The bare verb lists the gateways joined and whether each answers now.
package splice.share.command

import splice.core.server.ProfileKey
import splice.core.server.RemoteAnswer
import splice.core.terminal.CYAN
import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.topology.JoinConfig
import splice.core.topology.RemoteAddressRead
import splice.core.topology.RemoteAddresses
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.daemonclient.DaemonRestart
import splice.daemonclient.command.VerbExit
import splice.share.client.ShareAddress
import splice.share.server.IssuedKey
import splice.share.server.JoinedGateways
import splice.share.server.LaptopLogins
import splice.share.server.ServerProfiles
import splice.share.server.ServerSignedIn
import splice.share.server.ShareMachine
import splice.topology.GATEWAY_NAME_PATTERN
import splice.upstream.codemode.ProcessDispatchers

public const val JOIN_USAGE: String =
    "[<address> --key-stdin [--as <name>] | --leave <name>]   (the key is read from standard input)"

/** The line a key arrives on, read only once the rest of the command is sound; null when none came. */
public fun interface KeyLine {
    public operator fun invoke(): String?
}

public class JoinCommand(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val env: EnvReader,
    restarts: DaemonRestart,
) {
    private val file = ShareTopologyFile(err, JOIN_VERB, env)
    private val restart = ShareRestart(out, err, env, JOIN_VERB, restarts)
    private val logins = LaptopLogins(env).logins
    private val issued = IssuedKey(ServerProfiles(ProcessDispatchers().io()))

    public suspend fun run(args: List<String>, key: KeyLine): Int = when {
        args.isEmpty() -> list()
        args[0] == LEAVE_FLAG -> if (args.size == 2) leave(args[1]) else usage()
        else -> asked(args)?.let { join(it, key) } ?: usage()
    }

    /** The address and name [args] ask to join, or null when they are not that form: the key comes on stdin alone. */
    private fun asked(args: List<String>): JoinAsked? {
        val words = args.filterNot { it == KEY_STDIN }
        val keyed = args.size - words.size == 1 && words.firstOrNull()?.startsWith("-") == false
        return when {
            !keyed -> null
            words.size == 1 -> JoinAsked(words[0], null)
            words.size == NAMED_WORDS && words[1] == AS_FLAG -> JoinAsked(words[0], words[2])
            else -> null
        }
    }

    private suspend fun join(asked: JoinAsked, key: KeyLine): Int {
        val topology = file.loadedOrStarter() ?: return VerbExit.REFUSED
        val read = planned(asked, topology).then { plan ->
            val given = key().orEmpty().trim()
            issued.holder(plan.origin, given).then { RemoteAnswer.Had(AcceptedKey(plan, given, it)) }
        }
        return when (read) {
            is RemoteAnswer.Refused -> refused(read.why)
            is RemoteAnswer.Had -> kept(read.value, topology)
        }
    }

    /** Where [asked] joins and under which name, settled before the key is read; or why it can't. */
    private fun planned(asked: JoinAsked, topology: Topology): RemoteAnswer<JoinPlan> {
        val url = ShareAddress().address(asked.address)
        val why = RemoteAddresses.serverRefusal(url)
        val origin = logins.origin(url)
        if (why != null || origin == null) {
            // The address is not said back: what was typed may hold a password before its host.
            return RemoteAnswer.Refused("that is not a gateway's address" + why?.let { ": $it" }.orEmpty())
        }
        val held = topology.join.entries.firstOrNull { logins.origin(it.value.url) == origin }?.key
        val name = asked.name ?: held ?: nameOf(origin)
        return taken(topology, name, origin, held)?.let { RemoteAnswer.Refused(it) }
            ?: RemoteAnswer.Had(JoinPlan(name, origin, renewed = held != null))
    }

    private fun kept(accepted: AcceptedKey, topology: Topology): Int {
        val plan = accepted.plan
        val holder = accepted.holder
        val (name, origin) = plan
        val wanted = topology.copy(join = topology.join + (name to JoinConfig(origin)))
        // The table first: a file that refuses the edit says so and nothing of the key is kept.
        if (!plan.renewed && !file.saved(wanted, topology)) return VerbExit.REFUSED
        val device = logins.device(origin, ShareMachine(LogSink { err.line(it.trimEnd()) }).name())
        logins.signedIn(origin, device, accepted.signedIn())
        val until = holder.expiresAt?.let { ", until ${it.substringBefore('T')}" }.orEmpty()
        out.line("$GREEN✓$RESET joined $CYAN$name$RESET at $origin with ${holder.person}'s key ${holder.prefix}$until")
        out.line("  this build checks the gateway in splice status and doctor; it does not list its models here yet")
        out.line("  leave it with: ${CYAN}splice join $LEAVE_FLAG $name$RESET")
        // A new key for a gateway already joined is read from its file, so nothing restarts for it.
        return if (plan.renewed || restart.followed(wanted)) VerbExit.DONE else VerbExit.REFUSED
    }

    /** Why [name] can't be what the gateway at [origin] goes by here, or null when it can. [held] is the name it
     *  already has, when this machine joined it before. */
    private fun taken(topology: Topology, name: String, origin: String, held: String?): String? = when {
        held != null && held != name ->
            "$origin is already joined as $held; take that out first with splice join $LEAVE_FLAG $held"
        held != null -> null
        !Regex(GATEWAY_NAME_PATTERN).matches(name) ->
            "'$name' can't be a gateway's name, which is 1 to 63 of a-z, 0-9 or -; name it with $AS_FLAG <name>"
        name in topology.join ->
            "$name is already the gateway at ${topology.join.getValue(name).url}; name this one with $AS_FLAG <name>"
        topology.declaresProvider(name) -> "$name is already a provider here; name the gateway with $AS_FLAG <name>"
        else -> null
    }

    /** What [origin]'s gateway is called when nobody names it: its host's first label, or an address with its dots and
     *  colons as dashes. */
    private fun nameOf(origin: String): String {
        val host = RemoteAddresses.hostOf(origin).lowercase()
        val numeric = ':' in host || host.all { it.isDigit() || it == '.' }
        return (if (numeric) host else host.substringBefore('.')).replace(Regex("[^a-z0-9]+"), "-").trim('-')
    }

    private fun leave(name: String): Int {
        val topology = file.loaded() ?: return VerbExit.REFUSED
        val join = topology.join[name]
            ?: return refused("no gateway here is named '$name' (${CYAN}splice join$RESET lists them)")
        val wanted = topology.copy(join = topology.join - name)
        if (!file.saved(wanted, topology)) return VerbExit.REFUSED
        val using = commandsOn(topology, join.url)
        if (using.isEmpty()) {
            val _ = logins.forget(join.url)
            out.line("$GREEN✓$RESET left $name: its table and the key kept for ${join.url} are gone")
        } else {
            out.line("$GREEN✓$RESET left $name; its key stays, since ${using.joinToString(", ")} still runs there")
        }
        return if (restart.followed(wanted)) VerbExit.DONE else VerbExit.REFUSED
    }

    /** The remote commands here that sign in to the server at [url] with the same key. */
    private fun commandsOn(topology: Topology, url: String): List<String> = topology.remote.filterValues { remote ->
        val read = RemoteAddresses.read(remote.url) as? RemoteAddressRead.Read
        read != null && logins.origin(read.address.server) == logins.origin(url)
    }.keys.toList()

    private fun list(): Int {
        val topology = file.loaded() ?: return VerbExit.REFUSED
        if (topology.join.isEmpty()) {
            out.line("this machine has joined no gateway.")
            out.line("  on the gateway: ${CYAN}splice server key create --person <you> --device <this machine>$RESET")
            out.line("  then here: ${CYAN}splice join <address> --key-stdin$RESET")
        }
        JoinedGateways(env).readings(topology).forEach { out.line("  ${it.said()}") }
        return VerbExit.DONE
    }

    private fun refused(why: String): Int {
        err.line("$JOIN_VERB: $why")
        return VerbExit.REFUSED
    }

    private fun usage(): Int {
        err.line("usage: $JOIN_VERB $JOIN_USAGE")
        return VerbExit.BAD_USAGE
    }
}

/** What the command line asks to join: an address as typed, and the name `--as` gives it. */
private data class JoinAsked(val address: String, val name: String?)

/** A join settled before its key is read; [renewed] when this machine already joined the gateway at [origin]. */
private data class JoinPlan(val name: String, val origin: String, val renewed: Boolean)

/** A key the gateway took, not yet written anywhere. No data class: its text would hold the key. */
private class AcceptedKey(val plan: JoinPlan, private val key: String, val holder: ProfileKey) {
    fun signedIn(): ServerSignedIn = ServerSignedIn(holder.person, key, holder.prefix, holder.expiresAt)
}

private const val JOIN_VERB = "splice join"
private const val KEY_STDIN = "--key-stdin"
private const val AS_FLAG = "--as"
private const val LEAVE_FLAG = "--leave"

// why: `<address> --as <name>` is three words once --key-stdin is taken out.
private const val NAMED_WORDS = 3
