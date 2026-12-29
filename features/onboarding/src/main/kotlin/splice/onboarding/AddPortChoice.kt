// The port decision for the heads a team's provider definition declares (`splice add provider`, AddProviderCommand).
// `splice add <profile>` writes a provider alone since 0.7.0 and chooses no port.
package splice.onboarding

import splice.core.topology.Topology
import splice.core.util.HandledFailures
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URISyntaxException

// why: 3099 is the established first head listener; further heads start above the ports already declared.
private const val FIRST_HEAD_PORT = 3099

// why: TCP listener ports are unsigned 16-bit; a range must never wrap past this ceiling.
internal const val LAST_HEAD_PORT = 65_535

/** Proves that the proposed head port binds on the same IPv4 loopback address heads use. */
internal fun interface HeadPortBindable {
    fun on(port: Int): Boolean
}

// why: the JDK opens a ServerSocket with SO_REUSEADDR on, and on a Mac (BSD rules) that lets a bind to 127.0.0.1
// succeed beside another program's listener on the wildcard address, whose loopback traffic the head would then
// take. With it off, any listener a head's 127.0.0.1 would overlap refuses the bind, on Linux and on a Mac.
internal val jdkPortBindable = HeadPortBindable { port ->
    try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress("127.0.0.1", port))
        }
        true
    } catch (failure: java.io.IOException) {
        HandledFailures.record("add_prepare.bind_probe", failure)
        false
    }
}

/** Selects a head port from the bounded range, excluding declared listeners and proving each
 *  remaining candidate binds on the same IPv4 loopback address the head will use. */
internal class AddPortChoice(private val bindable: HeadPortBindable, private val lastHeadPort: Int) {
    fun floor(current: Topology): Int {
        val occupied = current.heads.values.map { it.port } + daemonPorts(current)
        return maxOf(occupied.maxOrNull() ?: 0, FIRST_HEAD_PORT - 1) + 1
    }

    /** The first port from [floor] up that nothing declares, [reserved] included, and that binds now. */
    fun choose(current: Topology, reserved: Collection<Int>, floor: Int): Int? {
        val taken = current.heads.values.map { it.port }.toSet() + reserved + daemonPorts(current) +
            current.providers.values.mapNotNull { localPort(it.baseUrl) }
        return (floor..lastHeadPort).firstOrNull { port -> port !in taken && bindable.on(port) }
    }

    /** The daemon's own listeners: its control plane, and LAN share's port while sharing is on. */
    private fun daemonPorts(current: Topology): List<Int> =
        listOfNotNull(current.daemon.controlPort, current.share.port.takeIf { current.share.enabled })

    private fun localPort(baseUrl: String): Int? {
        val uri = parsedUri(baseUrl) ?: return null
        val host = uri.host?.lowercase() ?: return null
        return uri.port.takeIf { it in 1..LAST_HEAD_PORT && loopbackHost(host) }
    }

    private fun parsedUri(baseUrl: String): URI? = try {
        URI(baseUrl)
    } catch (failure: URISyntaxException) {
        HandledFailures.record("add_port_choice.parse_uri", failure)
        null // the topology parser names an invalid URL after the port decision
    }

    private fun loopbackHost(host: String): Boolean =
        host == "localhost" || host == "localhost.localdomain" ||
            host == "::1" || host == "[::1]" || host.startsWith("127.")
}
