// NEW: server mode (docs/specs/server-mode.md, F1 `trusted_proxies`). Whose address a request came from. Behind a
// reverse proxy every connection comes from the proxy, and the client is in `X-Forwarded-For`, a header anyone can
// send. So it is believed only on a connection from an address in `[server] trusted_proxies`, and read from the right:
// the last address a trusted proxy did not add itself. From anyone else the header is ignored, and the connection's
// own address stands. A trusted proxy's word on the scheme and host a laptop reached the server at is taken the same
// way. Refused keys are said in the daemon log by that address, once each, then by count.
package splice.server.caller

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import splice.core.listen.IpLiterals
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.wire.HTTPS_SCHEME
import splice.core.wire.HTTP_SCHEME
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class ClientAddresses(trustedProxies: List<String>) {
    private val proxies = trustedProxies.mapNotNull(IpLiterals::prefix)

    /** The client's address: [peer], the connection's other end, unless that is a trusted proxy naming another in
     *  [forwardedFor] (every `X-Forwarded-For` value, joined by commas). */
    fun of(peer: String, forwardedFor: String?): String {
        return verified(peer, forwardedFor) ?: peer
    }

    /** The address a network access policy can use. A proxy without an identifiable client is not that client. */
    fun verified(peer: String, forwardedFor: String?): String? {
        if (!trusted(peer)) return peer.takeIf { IpLiterals.parse(it) != null }
        val hops = forwardedFor.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
        return hops.lastOrNull { !trusted(it) }?.takeIf { IpLiterals.parse(it) != null }
    }

    /** What a trusted proxy at [peer] says of the request in a header of its own, such as `X-Forwarded-Proto` ([value],
     *  every value of it joined by commas): the word of the proxy nearest this server. Null from anyone else, whose
     *  word on it is not taken, and for a header that is not there. */
    fun proxied(peer: String, value: String?): String? =
        value?.takeIf { trusted(peer) }?.split(',')?.map(String::trim)?.lastOrNull(String::isNotEmpty)

    /** The origin the laptop that sent [call] reached this server at, `scheme://host[:port]`: a trusted proxy's word on
     *  it, else the request's own Host header, else the address it connected to. [secure] is whether the listener
     *  speaks HTTPS itself. */
    fun reachedAt(call: ApplicationCall, secure: Boolean): String {
        val here = call.request.origin
        val headers = call.request.headers
        val scheme = proxied(here.remoteAddress, headers[HttpHeaders.XForwardedProto])?.lowercase()
            ?.takeIf { it == HTTP_SCHEME || it == HTTPS_SCHEME }
            ?: if (secure) HTTPS_SCHEME else HTTP_SCHEME
        val named = proxied(here.remoteAddress, headers[HttpHeaders.XForwardedHost]) ?: headers[HttpHeaders.Host]
        return "$scheme://${named?.takeIf(AUTHORITY::matches) ?: authority(here.localAddress, here.localPort)}"
    }

    /** [address] and [port] as a URL spells them: an IPv6 address goes in brackets. */
    private fun authority(address: String, port: Int): String =
        if (':' in address) "[$address]:$port" else "$address:$port"

    private fun trusted(address: String): Boolean {
        val ip = IpLiterals.parse(address) ?: return false
        return proxies.any { it.holds(ip) }
    }
}

// A host and an optional port, as a Host header names them: a name, an IPv4 address or a bracketed IPv6 one.
private val AUTHORITY = Regex("""^(\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]+)(:\d{1,5})?$""")

/** Says in [log] that a request was refused for its key, with the client's address: once per address, then by count,
 *  so a scanner trying keys is seen and cannot fill the log. The key itself is never part of a line. */
internal class RefusedCallers(private val log: LogSink) {
    private val named: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val unnamed = AtomicLong(0)

    fun refused(address: String, why: String) {
        val from = LogSafe.str(address)
        if (named.size < MAX_NAMED_CALLERS) {
            if (named.add(from)) log("[server] refused a request from $from: $why; later ones from it are not said\n")
        } else if (from !in named) {
            val count = unnamed.incrementAndGet()
            if (count and (count - 1) == 0L) {
                log("[server] refused $count requests from addresses past the first $MAX_NAMED_CALLERS for their key\n")
            }
        }
    }
}

// why: a team's own machines and its proxy are a handful of addresses; past 64 the callers are a scan, counted and
// said at each doubling, which bounds the log at one line per power of two.
private const val MAX_NAMED_CALLERS = 64
