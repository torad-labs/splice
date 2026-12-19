// Host-lookup noise on `splice share status`: probing candidate LAN domains (.lan, .local, .home, .internal) routinely
// raises UnknownHostException when a machine has no local DNS record for them. ShareAddresses must resolve cleanly
// without writing host-lookup warnings to stderr or DaemonLog.
package splice.share

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.topology.ShareConfig
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.share.server.AttachedPrefixes
import splice.share.server.ShareAddressResolver
import splice.share.server.SharePrefix
import java.net.InetAddress
import java.net.UnknownHostException

internal class ShareAddressesTest {
    private val lanIp = InetAddress.getByName("192.168.1.42")
    private val prefixes = AttachedPrefixes { listOf(SharePrefix(lanIp, 24, "en0")) }
    private val share = ShareConfig(enabled = true, port = 3097)

    @Test
    fun `unresolved candidate suffixes fall back to the LAN IP without emitting log noise`() {
        val daemonLogs = mutableListOf<String>()
        DaemonLog.install(LogSink { daemonLogs += it })
        try {
            val addresses = ShareAddressResolver(share, "devbox", prefixes) { host ->
                throw UnknownHostException(host)
            }
            val reach = addresses.reach()
            assertEquals("http://192.168.1.42:3097", reach.server)
            assertEquals(listOf("http://192.168.1.42:3097"), reach.addresses)
            assertEquals(emptyList<String>(), daemonLogs)
        } finally {
            DaemonLog.install(LogSink {})
        }
    }

    @Test
    fun `a later resolving suffix wins quietly after earlier candidates miss DNS`() {
        val daemonLogs = mutableListOf<String>()
        DaemonLog.install(LogSink { daemonLogs += it })
        try {
            val addresses = ShareAddressResolver(share, "devbox", prefixes) { host ->
                if (host == "devbox.local") arrayOf(lanIp) else throw UnknownHostException(host)
            }
            val reach = addresses.reach()
            assertEquals("http://devbox.local:3097", reach.server)
            assertEquals(listOf("http://192.168.1.42:3097"), reach.addresses)
            assertEquals(emptyList<String>(), daemonLogs)
        } finally {
            DaemonLog.install(LogSink {})
        }
    }
}
