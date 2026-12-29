package splice.mcp.harness

import splice.client.mcp.HUB_FRONT_CONNECT_MS
import splice.core.util.HandledFailures
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** The MCP front's loopback socket, which systemd opens apart from the installed binaries. */
internal class McpFrontSocket {
    /** Whether [port] takes a connection; [asker] names who asked when it does not. */
    fun answers(port: Int, asker: String): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), HUB_FRONT_CONNECT_MS) }
        true
    } catch (failure: IOException) {
        HandledFailures.record("$asker.probe_front", failure)
        false
    }
}
