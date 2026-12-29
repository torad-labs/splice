// LAN share (docs/specs/lan-share.md). `splice share`, the server's side: turn
// `[share]` on or off in splice.toml and restart so the listener follows, and print, for each command this machine
// offers, the address another machine adds it by. What is offered is the listener's own answer, asked on loopback, so
// the list is the daemon's, never a guess from the file. A port another program here holds is refused before the file
// changes: the listener could not open it, and a restart would not free it.
package splice.share.command

import splice.client.desktop.GATEWAY_BASE_URL
import splice.client.desktop.GATEWAY_DISCOVERY
import splice.client.desktop.GATEWAY_TOKEN
import splice.core.server.RemoteAnswer
import splice.core.server.ShareInfo
import splice.core.terminal.BOLD
import splice.core.terminal.CYAN
import splice.core.terminal.DIM
import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.SHARE_NODE_TOKEN
import splice.core.topology.ShareConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.daemonclient.DaemonRestart
import splice.daemonclient.command.VerbExit
import splice.share.server.DOOR_STARTING
import splice.share.server.ShareAddresses
import splice.share.server.ShareDirectory
import splice.share.server.ShareReach
import splice.share.server.SharedDoorLaunch
import splice.upstream.codemode.ProcessDispatchers
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket

public const val SHARE_USAGE: String = "on [--port N] | off | status"

/** How `splice share status` resolves this machine's reachable LAN addresses. */
public fun interface ShareReachReader {
    public operator fun invoke(share: ShareConfig, machine: String, log: LogSink): ShareReach
}

public class ShareCommand(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    env: EnvReader,
    restarts: DaemonRestart,
    private val reachOf: ShareReachReader = ShareReachReader { share, machine, log ->
        ShareAddresses(share, machine, log).reach()
    },
) {
    private val file = ShareTopologyFile(err, SHARE_VERB, env)
    private val restart = ShareRestart(out, err, env, SHARE_VERB, restarts)
    private val directory = ShareDirectory(ProcessDispatchers().io())

    public suspend fun run(args: List<String>): Int {
        val rest = args.drop(1)
        return when (args.firstOrNull()) {
            "on" -> on(rest)
            "off" -> if (rest.isEmpty()) switched(false, null) else usage()
            null, "status" -> if (rest.isEmpty()) status() else usage()
            else -> usage()
        }
    }

    private suspend fun on(rest: List<String>): Int = when {
        rest.isEmpty() -> switched(true, null)
        rest.size == 2 && rest[0] == "--port" -> rest[1].toIntOrNull()?.let { switched(true, it) } ?: usage()
        else -> usage()
    }

    private suspend fun switched(on: Boolean, port: Int?): Int {
        val current = file.loaded() ?: return VerbExit.REFUSED
        val wanted = current.copy(share = current.share.copy(enabled = on, port = port ?: current.share.port))
        if (!saved(wanted, current)) return VerbExit.REFUSED
        out.line("$GREEN✓$RESET sharing ${if (on) "on, port ${wanted.share.port}" else "off"} in ${file.path}")
        return when {
            !restart.followed(wanted) -> VerbExit.REFUSED
            on && restart.up(wanted) -> status()
            else -> VerbExit.DONE
        }
    }

    private suspend fun status(): Int {
        val share = (file.loaded() ?: return VerbExit.REFUSED).share
        if (!share.enabled) {
            out.line("sharing is off. ${CYAN}splice share on$RESET puts this one's door on your other machines.")
            return VerbExit.DONE
        }
        val here = "http://127.0.0.1:${share.port}"
        return when (val read = directory.read(here)) {
            is RemoteAnswer.Had -> sharing(share, read.value, directory.door(here))
            is RemoteAnswer.Refused -> {
                err.line("$SHARE_VERB: sharing is on in ${file.path}, but nothing here answers on it: ${read.why}")
                err.line("  is splice running? ${CYAN}splice restart$RESET")
                VerbExit.REFUSED
            }
        }
    }

    /** The door at [server] (door-network), the one add that puts another machine's `claude` on it, and the gateway
     *  variables a Claude Code without splice runs on it with. A door still starting is said, and so is why one does
     *  not answer at all. */
    private fun sharing(share: ShareConfig, info: ShareInfo, door: RemoteAnswer<SharedDoorLaunch>): Int {
        val reach = reachOf(share, info.machine, LogSink { err.line(it.trimEnd()) })
        val server = reach.server ?: run {
            err.line("$SHARE_VERB: ${info.machine} has no address on a LAN, so no other machine can reach it")
            return VerbExit.REFUSED
        }
        out.line("sharing is on: $BOLD$server$RESET, on ${info.machine}'s LAN and tailnet")
        when (door) {
            is RemoteAnswer.Had -> doorLines(server, door.value)
            is RemoteAnswer.Refused -> return doorless(door.why)
        }
        val others = reach.addresses - server
        if (others.isNotEmpty()) out.line("${DIM}by address: ${others.joinToString(", ")}$RESET")
        return VerbExit.DONE
    }

    /** Why this machine's door gave no launch: it is still starting, which ends by itself, or [why]. */
    private fun doorless(why: String): Int {
        if (DOOR_STARTING in why) {
            out.line("  its door is still starting; ${CYAN}splice share status$RESET again in a moment")
            return VerbExit.DONE
        }
        err.line("$SHARE_VERB: its door does not answer: $why")
        return VerbExit.REFUSED
    }

    /** The door at [server]: how many models it serves, the one add that puts another machine's `claude` on it, and the
     *  gateway-mode variables a Claude Code without splice runs on it with. */
    private fun doorLines(server: String, door: SharedDoorLaunch) {
        val address = "$server/$DOOR_SEGMENT"
        val models = if (door.rows.isEmpty()) "no account signed in yet" else "${door.rows.size} models"
        out.line("  ${"door".padEnd(COMMAND_PAD)} $address  $DIM$models$RESET")
        out.line("on another machine, run this, then start claude-remote in a terminal:")
        out.line("  ${CYAN}splice remote add $server --as claude-remote$RESET")
        out.line("a Claude Code without splice runs on it with:")
        out.line("  $GATEWAY_BASE_URL=$address")
        out.line("  $GATEWAY_TOKEN=$SHARE_NODE_TOKEN")
        out.line("  $GATEWAY_DISCOVERY=1")
        door.model?.takeIf(String::isNotBlank)?.let { out.line("  $SHARE_MODEL_ENV=$it") }
        out.line("  $SHARE_WINDOW_ENV=${door.window}")
    }

    /** [wanted] written to splice.toml, unless it shares on a port this machine can't open, said in the OS's words
     *  (held by another program, or below 1024 for a user on Linux). This machine's own share listener holds its port
     *  while sharing is on, and answers there. [current] is the read [wanted] was built from. */
    private suspend fun saved(wanted: Topology, current: Topology): Boolean {
        val port = wanted.share.port
        val refusal = if (wanted.share.enabled) bindRefusal(port) else null
        if (refusal != null && directory.read("http://127.0.0.1:$port") !is RemoteAnswer.Had) {
            val another = "${CYAN}splice share on --port <N>$RESET"
            err.line("$SHARE_VERB: port $port can't be opened here ($refusal); choose another with $another")
            return false
        }
        return file.saved(wanted, current)
    }

    /** Why [port] can't be bound on every address, as the share listener binds it, in the OS's words; null when it can,
     *  or when it is no port at all, which the writer refuses in its own words. */
    private fun bindRefusal(port: Int): String? {
        if (port !in 0..UShort.MAX_VALUE.toInt()) return null
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(port))
            }
            null
        } catch (refused: BindException) {
            refused.message ?: "the OS refused it"
        }
    }

    private fun usage(): Int {
        err.line("usage: splice share $SHARE_USAGE")
        return VerbExit.BAD_USAGE
    }
}

private const val SHARE_VERB = "splice share"
private const val SHARE_MODEL_ENV = "ANTHROPIC_MODEL"
private const val SHARE_WINDOW_ENV = "CLAUDE_CODE_MAX_CONTEXT_TOKENS"
