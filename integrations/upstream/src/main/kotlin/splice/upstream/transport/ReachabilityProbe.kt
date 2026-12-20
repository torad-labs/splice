// NEW: split from UpstreamTransport — the out-of-band TCP reachability probe.
package splice.upstream.transport

import splice.core.util.HandledFailures
import splice.upstream.ProviderProbe
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

// why: bounds the out-of-band reachability probe so a silent host cannot hold it.
internal const val REACHABILITY_PROBE_TIMEOUT_MS: Long = 3_000L

// why: the standard ports for a URL that names none.
private const val DEFAULT_HTTPS_PORT = 443

// why: the standard ports for a URL that names none.
private const val DEFAULT_HTTP_PORT = 80

internal class ReachabilityProbe(private val timeoutMs: Long = REACHABILITY_PROBE_TIMEOUT_MS) {
    fun reachable(url: String): ProviderProbe = ProviderProbe {
        val target = probeTarget(url) ?: return@ProviderProbe true
        try {
            Socket().use { socket -> socket.connect(target, timeoutMs.toInt()) }
            true
        } catch (failure: ConnectException) {
            HandledFailures.record("upstream.transport.probe_connect_refused", failure)
            false
        } catch (failure: IOException) {
            HandledFailures.record("upstream.transport.probe_io", failure)
            true
        }
    }

    private fun probeTarget(url: String): InetSocketAddress? {
        val parsed = try {
            URI(url)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("upstream.transport.parse_probe_uri", failure)
            return null
        }
        val host = parsed.host ?: return null
        val port = when {
            parsed.port > 0 -> parsed.port
            parsed.scheme.equals("http", ignoreCase = true) -> DEFAULT_HTTP_PORT
            else -> DEFAULT_HTTPS_PORT
        }
        return InetSocketAddress(host, port)
    }
}
