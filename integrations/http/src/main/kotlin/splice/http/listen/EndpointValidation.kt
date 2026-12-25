// NEW (#885): endpoint validation for inherited descriptors, separated from Netty channel wrapping so both loopback
// listeners (`control`, `head-*`) and non-loopback team server listeners (`server`, IPv4 or IPv6) are verified against
// their expected address and port before anything is adopted.
package splice.http.listen

import splice.core.listen.IpLiterals
import splice.core.util.HandledFailures
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** Every loopback-only listener (`control` and `head-*`) binds this address and nothing wider. */
internal const val ADOPTED_LOOPBACK: String = "127.0.0.1"

/** What endpoint a listener expects an inherited descriptor to hold. By default only IPv4 loopback (`127.0.0.1`) is
 *  accepted; setting [allowNonLoopback] to true (for the team `server` listener) allows matching [host] on any
 *  interface, IPv4 or IPv6, including an IPv6 dual-stack wildcard (`::`) when [host] is `0.0.0.0`. */
public data class ExpectedEndpoint(
    val port: Int,
    val host: String = ADOPTED_LOOPBACK,
    val allowNonLoopback: Boolean = false,
) {
    /** Whether a socket bound on [actualHost], an IP literal, is one this listener serves on. */
    public fun accepts(actualHost: String): Boolean {
        if (!allowNonLoopback) return actualHost == ADOPTED_LOOPBACK
        val actual = IpLiterals.parse(actualHost) ?: return false
        val expected = IpLiterals.parse(host)
        return when {
            expected != null -> actual == expected || isDualStackWildcard(expected, actual)
            host.equals("localhost", ignoreCase = true) -> actual.isLoopbackAddress
            else -> resolvedAddresses().any { it == actual }
        }
    }

    /** Dual-stack wildcard: systemd `ListenStream=PORT` or `[::]:PORT` binds an AF_INET6 wildcard socket that accepts
     *  both IPv4 and IPv6 traffic, matching `[server] listen = "0.0.0.0:PORT"`. */
    private fun isDualStackWildcard(expected: InetAddress, actual: InetAddress): Boolean =
        expected is Inet4Address && expected.isAnyLocalAddress &&
            actual is Inet6Address && actual.isAnyLocalAddress

    private fun resolvedAddresses(): List<InetAddress> = try {
        InetAddress.getAllByName(host).toList()
    } catch (failure: UnknownHostException) {
        HandledFailures.record("http.endpointValidation.resolveHost", failure)
        emptyList()
    }
}

/** Outcome of validating inherited descriptors against their expected endpoints. */
internal data class EndpointValidationResult(
    val reasons: List<String>,
    val left: Map<String, String>,
)

internal class EndpointValidation(private val inspector: DescriptorInspector) {
    fun validate(fds: Map<String, Int>, expected: Map<String, ExpectedEndpoint>): EndpointValidationResult {
        val reasons = mutableListOf<String>()
        val left = linkedMapOf<String, String>()
        fds.forEach { (name, fd) ->
            val spec = expected[name]
            val facts = inspector.inspect(fd)
            when {
                facts == null -> reasons += "malformed: descriptor $fd for '$name' is not a TCP socket"
                spec == null ->
                    left[name] = "wrong_endpoint: '$name' is not configured, so it stays with the manager"
                !spec.accepts(facts.address) ->
                    reasons += "wrong_endpoint: '$name' is ${formatEndpoint(facts.address, facts.port)}, " +
                        "expected ${formatEndpoint(spec.host, spec.port)}"
                // A port splice.toml moved since `splice restart` last laid the sockets: the old socket stays with
                // the manager, and the listener binds the port the file names now.
                facts.port != spec.port ->
                    left[name] = "wrong_endpoint: '$name' is on port ${facts.port}, " +
                        "splice.toml names ${spec.port}, so it binds its own port"
                !facts.listening -> reasons += "non_listening: '$name' on port ${facts.port} is not listening"
            }
        }
        return EndpointValidationResult(reasons, left)
    }

    private fun formatEndpoint(host: String, port: Int): String =
        if (':' in host) "[$host]:$port" else "$host:$port"
}
