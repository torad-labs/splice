// NEW: `splice listeners` and `splice capabilities` — what a socket manager needs to hold splice's ports for it. The
// inventory is the boot parse's own answer (the same findings pass `check-config` runs, then the same control-port
// resolution the daemon uses), so a second list of ports never exists beside it. Read-only: nothing is bound, written
// or started.
package splice.app.cli

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.listen.LISTEN_FDNAMES
import splice.core.listen.ListenerNames
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import splice.daemonclient.DaemonSettings
import splice.http.listen.DescriptorAdoption
import splice.topology.BootSettings
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import splice.topology.RetiredSettings
import splice.topology.TopologyLoader
import java.nio.file.Files

/** Every address splice listens on is loopback; a socket manager binds exactly this and nothing wider. */
private const val LISTEN_BIND = "127.0.0.1"

// why: version 1 of the hand-off contract a socket manager reads, bumped only when the contract itself changes.
private const val PROTOCOL = 1

internal class ListenerInventory(
    private val env: EnvReader,
    private val out: TerminalOutput = TerminalOutput(::println),
    private val errors: TerminalOutput = TerminalOutput { System.err.println(it) },
) {
    private val names = ListenerNames()

    /** 0 with the JSON on stdout; [CONFIG_REFUSED_EXIT] with the findings on stderr when boot would refuse. */
    fun print(): Int {
        val path = TopologyLoader.configPath(env)
        val text = if (!Files.exists(path)) {
            null
        } else {
            try {
                Files.readString(path)
            } catch (failure: java.io.IOException) {
                errors.line("splice: splice.toml cannot be read: ${SafeFailureText.render(failure)}")
                return CONFIG_REFUSED_EXIT
            }
        }
        val topology = if (text == null) {
            null
        } else {
            val dir = path.toAbsolutePath().parent ?: path
            val beside = BootSettings(retired = RetiredSettings(env))
            when (val read = ConfigFindings.read(text, dir, configDir = dir, beside = beside)) {
                is ConfigRead.Ready -> read.topology
                is ConfigRead.Refused -> {
                    errors.line("splice: ${SafeFailureText.render(TopologyRefusal(read.findings))}")
                    return CONFIG_REFUSED_EXIT
                }
            }
        }
        val control = DaemonSettings(errors).controlPort(topology, env)
        out.line(
            buildJsonObject {
                put(
                    "listeners",
                    buildJsonArray {
                        add(row("control", null, names.control, LISTEN_BIND, control))
                        topology?.heads?.forEach { (key, head) ->
                            add(row("head", key, names.head(key), LISTEN_BIND, head.port))
                        }
                        topology?.server?.address?.let { address ->
                            add(row("server", null, names.server, address.host, address.port))
                        }
                    },
                )
            }.toString(),
        )
        return 0
    }

    private fun row(role: String, head: String?, name: String, bind: String, port: Int) = buildJsonObject {
        put("role", role)
        if (head != null) put("head", head)
        put("name", name)
        put("bind", bind)
        put("port", port)
    }
}

/** Every reason a hand-off is refused, in the order a reader meets them: what the boot parse finds in the
 *  environment, what the descriptor check finds in /proc, and what the machine itself decides. A socket for a
 *  listener splice.toml no longer names, or on a loopback port it no longer names, is no refusal since Oct 29, 2026:
 *  it stays with the manager and the listener binds its own port (`stale_socket`). wrong_endpoint is now only a
 *  socket that is not on loopback. */
private val refusals: List<String> =
    listOf("duplicate", "malformed", "wrong_endpoint", "non_listening", "native_unavailable")

/** What this jar can do about inherited sockets, so a manager asks instead of guessing from a version. */
internal class CapabilityReport(
    private val out: TerminalOutput = TerminalOutput(::println),
    private val adoption: DescriptorAdoption = DescriptorAdoption(),
) {
    fun print(): Int {
        // WHY THIS ASKS THE MACHINE AND NOT ONLY THE JAR (2026-10-10): adopt_inherited says this build implements
        // adoption; whether the native transport LOADS here is a separate fact, and a socket manager has to know it
        // BEFORE it stops the running daemon to hand the sockets over. Unavailable here = a refused boot there.
        val cause = adoption.nativeUnavailableCause()
        out.line(
            buildJsonObject {
                put(
                    "socket_activation",
                    buildJsonObject {
                        put("adopt_inherited", true)
                        put("protocol", PROTOCOL)
                        put("matches_by", LISTEN_FDNAMES)
                        put("control_required", true)
                        put("missing_head", "self-bind")
                        put("stale_socket", "left-with-manager")
                        put(
                            "native_transport",
                            buildJsonObject {
                                put("available", cause == null)
                                cause?.let { put("cause", it) }
                            },
                        )
                        put("refuses", buildJsonArray { refusals.forEach { add(it) } })
                    },
                )
            }.toString(),
        )
        return 0
    }
}
