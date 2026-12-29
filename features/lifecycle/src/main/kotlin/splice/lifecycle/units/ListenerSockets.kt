// NEW (Oct 29, 2026; the restart already sends a message saying the server is restarting so the user
// knows, and the new daemon just takes over; then socket activation was agreed): systemd holds every
// port splice listens on, so a restart fails no request. Between the old daemon's exit and the new one's bind nothing
// listened, and Claude Code printed ECONNREFUSED; a request on a connection the stopping daemon closed printed
// ECONNRESET. With a socket unit per listener, a client that connects during a restart waits in the kernel's accept
// queue and the next daemon answers it (the daemon's side, adoption and the pause at drain start, is in
// integrations/http/listen). `splice restart` lays the sockets from splice.toml, one per listener, named for it, since
// the daemon matches a handed socket by its name. A host wrapper was meant to hold these ports (Oct 10) and vendors no
// splice since Oct 25, so splice lays them itself, beside splice.service, in splice's units folder.
package splice.lifecycle.units

import splice.core.listen.IpLiterals
import splice.core.listen.ListenerNames
import splice.core.terminal.TerminalOutput
import splice.core.topology.ServerAddress
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.http.listen.ExpectedEndpoint
import java.nio.file.Files
import java.nio.file.Path

/** One listener's bind target for a systemd socket unit: loopback by default, or `[server] listen`'s IP literal. */
public data class ListenerSocketTarget(val port: Int, val host: String = LOOPBACK_BIND)

/** What a restart through the daemon's unit does first about the sockets systemd holds for the daemon. [listeners] is
 *  each listener's name, as the daemon matches a handed socket, to its bind target. */
public interface RestartSockets {
    /** Why this restart would leave no daemon serving, or null: the next one refuses a `server` socket on another
     *  address than [server], and a restart that runs inside [unit] cannot lay that socket again. */
    public fun refusal(unit: String, server: ServerAddress?): String?

    /** Whether [prepare] would stop the daemon whole, cutting every turn it runs, to hand its ports to systemd. */
    public fun stopsDaemon(unit: String, listeners: Map<String, ListenerSocketTarget>): Boolean

    public fun prepare(unit: String, listeners: Map<String, ListenerSocketTarget>)
}

/** The cgroup membership of the process running a restart, as /proc/self/cgroup reads. */
public fun interface OwnCgroup {
    public fun read(): String
}

/** The daemon's listening sockets as systemd units, laid through [units]. [cgroup] is read to keep a restart started
 *  inside splice.service from stopping the daemon it runs under. */
public class ListenerSockets(
    private val units: SpliceUnits,
    private val output: TerminalOutput,
    private val cgroup: OwnCgroup = OwnCgroup {
        Cancellables.runCatchingBestEffort { Files.readString(Path.of("/proc/self/cgroup")) }
            .onFailure { HandledFailures.record("lifecycle.listener_sockets.read_cgroup", it) }
            .getOrNull().orEmpty()
    },
) : RestartSockets {
    /** Unit name to splice's bytes for each loopback listener's socket. */
    public fun templates(listeners: Map<String, Int>): Map<String, ByteArray> =
        templatesFor(listeners.mapValues { ListenerSocketTarget(it.value) })

    /** Unit name to splice's bytes for each listener's socket. A listener whose name a unit name cannot carry, or
     *  whose host is not an IP literal systemd's `ListenStream=` accepts, gets none and binds its own port. */
    public fun templatesFor(listeners: Map<String, ListenerSocketTarget>): Map<String, ByteArray> {
        val carried = listeners.filter { (name, target) ->
            CARRIED.matches(name) && target.port in PORTS && IpLiterals.parse(target.host) != null
        }
        return carried.entries.associate { (name, target) ->
            val address = if (':' in target.host) "[${target.host}]:${target.port}" else "${target.host}:${target.port}"
            val unit = SLOT.replace(LISTENER_TEMPLATE) { if (it.value == NAME_SLOT) name else address }
            unitName(name) to unit.encodeToByteArray()
        }
    }

    /** Before systemd restarts [unit]: when it is splice.service and systemd already holds every listener's port, as
     *  splice laid it, nothing is done, and the restart queues every request for the next daemon. Otherwise the daemon
     *  is stopped first, since systemd cannot take a port the daemon holds; the sockets of listeners splice.toml no
     *  longer has go, each socket is laid and started, and the restart that follows starts the daemon on them. */
    override fun prepare(unit: String, listeners: Map<String, ListenerSocketTarget>) {
        if (unit != DAEMON_UNIT_NAME) return
        val named = templatesFor(listeners)
        val wanted = ownable(named)
        (named - wanted.keys).keys.mapNotNull(units::overriding).forEach {
            output.line("splice: $it is not splice's, so this restart leaves that socket to its owner")
        }
        val stale = staleSockets(named)
        if (heldAsWanted(wanted, stale) || !releasePorts(wanted.keys + stale)) return
        if (stale.isNotEmpty()) {
            units.systemctl(listOf("disable") + stale)
            stale.forEach(units::remove)
            units.systemctl(listOf("daemon-reload"))
        }
        units.lay(wanted)
        units.systemctl(listOf("enable", "--now") + wanted.keys)
        val unheld = wanted.keys.filterNot(::running)
        if (unheld.isNotEmpty()) {
            output.line(
                "splice: systemd did not take ${unheld.joinToString(", ")}, so those listeners bind their own " +
                    "ports and a restart can still fail their requests. " +
                    "See: systemctl --user status ${unheld.first()}",
            )
        }
    }

    override fun refusal(unit: String, server: ServerAddress?): String? =
        if (unit == DAEMON_UNIT_NAME && insideDaemonUnit()) movedServer(server) else null

    /** [prepare]'s own decision, asked before the restart picks which compactions to wait for. */
    override fun stopsDaemon(unit: String, listeners: Map<String, ListenerSocketTarget>): Boolean {
        if (unit != DAEMON_UNIT_NAME) return false
        val named = templatesFor(listeners)
        return !heldAsWanted(ownable(named), staleSockets(named)) && !insideDaemonUnit()
    }

    /** The sockets splice may lay, stop and start: not one the person's own file of that name decides. */
    private fun ownable(named: Map<String, ByteArray>): Map<String, ByteArray> =
        named.filterKeys { units.overriding(it) == null }

    /** The sockets splice laid for listeners splice.toml no longer has; a file without its marker is another's. */
    private fun staleSockets(named: Map<String, ByteArray>): List<String> =
        (units.laid().filter(::isListenerSocket) - named.keys).filter { units.markedBytes(it) != null }

    private fun heldAsWanted(wanted: Map<String, ByteArray>, stale: List<String>): Boolean =
        stale.isEmpty() && wanted.all { (name, bytes) -> units.holds(name, bytes) && running(name) }

    /** Each line of /proc/self/cgroup ends in a path whose folders are the units the process is in. */
    private fun insideDaemonUnit(): Boolean = cgroup.read().lineSequence().any { line ->
        DAEMON_UNIT_NAME in line.substringAfterLast(':').split('/')
    }

    /** Why no daemon started on the sockets systemd holds now would serve: every boot refuses a `server` socket on an
     *  address that is not [server]'s, by the same [ExpectedEndpoint] asked here. Null when there is no such socket. */
    internal fun movedServer(server: ServerAddress?): String? {
        val named = server ?: return null
        val held = serverHost() ?: return null
        return if (ExpectedEndpoint(named.port, named.host, allowNonLoopback = true).accepts(held)) {
            null
        } else {
            "[server] listen names ${named.host}, but systemd holds the server's port on $held, so the restarted " +
                "daemon would refuse to boot; run `splice restart` from a terminal"
        }
    }

    /** The address of the `server` socket systemd holds as splice laid it; null when it holds none. */
    private fun serverHost(): String? {
        val name = unitName(ListenerNames().server)
        val bytes = units.markedBytes(name)?.takeIf { running(name) && units.ours(name, it) } ?: return null
        return bytes.decodeToString().lineSequence().first { it.startsWith(LISTEN_STREAM) }
            .removePrefix(LISTEN_STREAM).substringBeforeLast(':').removeSurrounding("[", "]")
    }

    /** Only listeners systemd was actually holding for this installation are part of an upgrade's rollback. */
    internal fun held(): Held? {
        val active = units.laid().filter(::isListenerSocket).mapNotNull { name ->
            val bytes = units.markedBytes(name) ?: return@mapNotNull null
            if (running(name) && units.ours(name, bytes)) name to bytes else null
        }.toMap()
        return if (active.isEmpty()) null else Held(active)
    }

    internal inner class Held(private val sockets: Map<String, ByteArray>) {
        /** A refused start can leave the sockets in service-start-limit-hit. Hand those ports back before
         *  starting the old daemon, without laying, enabling or retiring any unit. A new override wins. */
        fun prepare(): Boolean {
            val down = sockets.keys.filterNot(::running)
            if (down.isEmpty()) return false
            val ours = sockets.filter { (name, bytes) -> units.ours(name, bytes) }.keys
            val lost = down.intersect(ours)
            if (lost.isEmpty() || !releasePorts(ours)) return false
            units.systemctl(listOf("reset-failed", DAEMON_UNIT_NAME) + lost)
            units.systemctl(listOf("start") + ours)
            return true
        }

        /** A healthy Java process can have bound these ports itself. Check the manager after it answers. */
        fun missing(): List<String> = sockets.filterNot { (name, bytes) ->
            running(name) && units.ours(name, bytes)
        }.keys.toList()
    }

    private fun releasePorts(names: Collection<String>): Boolean {
        if (insideDaemonUnit()) {
            output.line(
                "splice: this restart runs inside $DAEMON_UNIT_NAME, so it leaves the ports to the daemon; " +
                    "run `splice restart` from a terminal to hand them to systemd",
            )
            return false
        }
        output.line(
            "splice: handing splice's ports to systemd, so a restart's requests wait for the next daemon; " +
                "this restart stops the daemon first",
        )
        // Stop sockets first: a queued request could otherwise start the daemon again on its own ports.
        val held = names.filter(::running)
        if (held.isNotEmpty()) units.systemctl(listOf("stop") + held)
        units.systemctl(listOf("stop", DAEMON_UNIT_NAME))
        return true
    }

    private fun running(name: String): Boolean = units.systemctl(listOf("is-active", "--quiet", name)) != null

    private fun unitName(listener: String): String = "$PREFIX$listener.socket"

    private fun isListenerSocket(name: String): Boolean {
        val names = ListenerNames()
        return name == unitName(names.control) || name == unitName(names.server) || HEAD_SOCKET.matches(name)
    }
}

private const val LOOPBACK_BIND = "127.0.0.1"
private const val LISTEN_STREAM = "ListenStream="
private const val LISTENER_TEMPLATE =
    "# splice-owned unit: `splice restart` lays this file from splice.toml and replaces it whenever the port " +
        "changes, so an\n" +
        "# edit here does not last. A unit of the same name in ~/.config/systemd/user overrides it.\n" +
        "[Unit]\n" +
        "Description=Splice's @NAME@ port, held across daemon restarts so a request waits for the next daemon\n" +
        "\n" +
        "[Socket]\n" +
        "# systemd holds the port, so a client that connects while the daemon restarts waits in the kernel's " +
        "accept queue and\n" +
        "# the next daemon answers it. The daemon finds this socket by its name, never by its position.\n" +
        "$LISTEN_STREAM@ADDRESS@\n" +
        "FileDescriptorName=@NAME@\n" +
        "Service=splice.service\n" +
        "\n" +
        "[Install]\n" +
        "WantedBy=sockets.target\n"
private const val PREFIX = "splice-"
private const val NAME_SLOT = "@NAME@"
private val HEAD_SOCKET = Regex("splice-head-.+[.]socket")
private val SLOT = Regex("@NAME@|@ADDRESS@")

// why: a unit name and a FileDescriptorName both carry these as written; anything else would be escaped or refused.
private val CARRIED = Regex("[A-Za-z0-9_.-]{1,200}")

// why: the highest TCP port; a socket unit for a port past it would be refused by systemd, so none is laid.
private const val HIGHEST_PORT = 65_535
private val PORTS = 1..HIGHEST_PORT
