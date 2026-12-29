// NEW: LAN share (docs/specs/lan-share.md). The address another machine reaches this one's share port by, as
// `splice share status` prints it. A name is printed only once this machine has checked that it resolves to one of its
// own addresses on the LAN, the ones the listener admits a request from: on a Mac on Tailscale, the bare host name
// resolves to its Tailscale address, which the listener admits only from a peer of the same tailnet (door-network), so
// the name under `.lan` is preferred: it resolves to the LAN, which every machine of the house reaches.
// With no such name, the LAN address itself is printed, which works until the router hands out another.
package splice.share.server

import splice.core.topology.ShareConfig
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/** This machine's share port as another machine on its LAN reaches it: [server] by the name that resolves there, or by
 *  its LAN address when no name does, or null when this machine has no address on a LAN at all; and [addresses], the
 *  same port by each of its LAN IPv4 addresses. */
public data class ShareReach(val server: String?, val addresses: List<String>)

/** Resolves a candidate host name to its addresses, as [InetAddress.getAllByName] does. */
public fun interface HostLookup {
    public operator fun invoke(name: String): Array<InetAddress>
}

internal class ShareAddresses(share: ShareConfig, machine: String, log: LogSink) {
    private val resolver = ShareAddressResolver(
        share,
        machine,
        HostPrefixes(log),
        HostLookup(InetAddress::getAllByName),
    )

    public fun reach(): ShareReach = resolver.reach()
}

internal class ShareAddressResolver(
    private val share: ShareConfig,
    private val machine: String,
    private val prefixes: AttachedPrefixes,
    private val lookup: HostLookup,
) {
    // The domains a house router, mDNS or a home DNS puts a machine's short name under, in the order a house most
    // often answers them.
    private val lanDomains = listOf("lan", "local", "home", "internal")

    fun reach(): ShareReach {
        // One reading of this machine's networks, for the addresses and for which of them are on a LAN.
        val attached = prefixes.now()
        val admission = LanAdmission(machine, share.hostnames, AttachedPrefixes { attached })
        val lan = attached.orEmpty().map { it.address }
            .filter { !it.isLoopbackAddress && admission.refusal(it.hostAddress) == null }
        val named = names().firstOrNull { name -> resolved(name).any { it in lan } }
        val addresses = lan.filterIsInstance<Inet4Address>().map { it.hostAddress }.distinct()
        val host = named ?: addresses.firstOrNull()
        return ShareReach(host?.let(::at), addresses.map(::at))
    }

    private fun at(host: String): String = "http://$host:${share.port}"

    /** This machine's names, the person's own first: `[share] hostnames`, its full host name when that has a domain,
     *  then its short name under each domain a house router or mDNS puts it in, then the short name bare. */
    private fun names(): List<String> {
        val full = machine.lowercase().trimEnd('.')
        val short = full.substringBefore('.')
        val domained = listOf(full).filter { '.' in it }
        return (share.hostnames + domained + lanDomains.map { "$short.$it" } + short).distinct()
    }

    private fun resolved(name: String): List<InetAddress> = try {
        lookup(name).toList()
    } catch (failure: UnknownHostException) {
        // Candidate LAN suffixes (.lan, .local, .home, .internal) routinely miss DNS; record in the
        // ring buffer without emitting stderr/daemon-log noise.
        HandledFailures.record("share_addresses.resolve_host", failure, LogSink {})
        emptyList()
    }
}

/** This machine's name as the OS gives it, which an address another machine adds names and the listener answers to. */
public class ShareMachine(private val log: LogSink) {
    public fun name(): String = Cancellables.runCatchingCancellable { InetAddress.getLocalHost().hostName }
        .getOrElse { failure ->
            log("[share] this machine's name could not be read (${SafeFailureText.render(failure)})\n")
            LOCALHOST
        }
}

// What this machine is called when the OS can't say: an address naming it by IP is still answered.
internal const val LOCALHOST = "localhost"
