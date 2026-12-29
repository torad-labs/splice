// NEW: split from UpstreamTransport — the out-of-band TCP reachability probe.
package splice.upstream.transport

import splice.core.util.HandledFailures
import splice.upstream.ProviderProbe
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException

// why: the probe runs while a round is parked past its idle tier, so a long wait would delay the decision it informs; a
// timeout reads as inconclusive, never as gone, so giving up early costs one poll.
internal const val REACHABILITY_PROBE_TIMEOUT_MS: Long = 3_000L

// why: the standard ports for a URL that names none.
private const val DEFAULT_HTTPS_PORT = 443

// why: the same for http (a gateway on the LAN). Dialling 443 there is refused, which would read as a dead path and end
// a turn whose model is thinking in silence on a live one.
private const val DEFAULT_HTTP_PORT = 80

// why: the highest TCP port there is; a URL can state a higher one, which nothing can dial.
private const val MAX_PORT = 65_535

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

    /** Where [url] is dialled, or null for one that names no place to dial, which says nothing of the upstream. */
    private fun probeTarget(url: String): InetSocketAddress? {
        val parsed = try {
            URI(url)
        } catch (failure: URISyntaxException) {
            HandledFailures.record("upstream.transport.parse_probe_uri", failure)
            return null
        }
        val host = parsed.host ?: return null
        val port = when {
            parsed.port > 0 -> parsed.port
            parsed.scheme.equals("http", ignoreCase = true) -> DEFAULT_HTTP_PORT
            else -> DEFAULT_HTTPS_PORT
        }
        return if (port > MAX_PORT) null else InetSocketAddress(host, port)
    }
}
