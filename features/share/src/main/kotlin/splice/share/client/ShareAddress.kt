// NEW: LAN share (docs/specs/lan-share.md) and door-network (docs/specs/door-network.md, decisions 4 and 6). How an
// address a person types names another machine's splice: over http when it names no scheme, on the share port when it
// names a server over http and no port, and its door at `<server>/door`. Moved out of RemoteNames when `splice desktop
// on --door` came to read an address as `splice remote add` reads one.
package splice.share.client

import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.SHARE_DEFAULT_PORT
import splice.core.util.HandledFailures
import java.net.URI

public class ShareAddress {
    /** [text] as an address: trimmed, and over http when it names no scheme, as a machine prints its own. */
    public fun address(text: String): String = text.trim().let { if ("://" in it) it else "http://$it" }

    /** [server] (`http://devbox`) on the share port when it is over http and names no port, as a machine sharing its
     *  commands and its door listened there before share mode was removed (door-network); as it is otherwise. */
    public fun onSharePort(server: String): String = try {
        val uri = URI.create(server)
        val bare = uri.scheme.equals("http", ignoreCase = true) && uri.port == -1
        // An address may end in a colon and name no port after it (`http://devbox:`).
        uri.rawAuthority?.takeIf { bare }?.let { "http://${it.removeSuffix(":")}:$SHARE_DEFAULT_PORT" } ?: server
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("cli.remote_names.parse_share_url", failure)
        server
    }

    /** [address] without a trailing slash when it names a server and nothing after it (`http://devbox.lan:3097`);
     *  null when it names more, as a command's address does, or no server (`http:///`). */
    public fun serverOnly(address: String): String? = try {
        val uri = URI.create(address)
        val alone = uri.rawPath.orEmpty().trim('/').isEmpty() && uri.rawQuery == null && uri.rawFragment == null
        address.trimEnd('/').takeIf { alone && uri.rawAuthority != null }
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("cli.remote_names.parse_server_url", failure)
        null
    }

    /** [text] as the address of another machine's door (`devbox.lan`, `http://devbox.lan:3097`, or either with
     *  `/door`): `http://devbox.lan:3097/door`, on the share port where it names none over http. Null when it names
     *  anything else there, a command's address or a query. */
    public fun door(text: String): String? {
        val address = address(text)
        val server = serverOnly(address) ?: doorServer(address) ?: return null
        return URI.create(server).host?.let { "${onSharePort(server)}/$DOOR_SEGMENT" }
    }

    /** The server [address] names when it names that server's door and nothing more; null otherwise. */
    private fun doorServer(address: String): String? = try {
        val uri = URI.create(address)
        val door = uri.rawPath.orEmpty().trim('/') == DOOR_SEGMENT && uri.rawQuery == null && uri.rawFragment == null
        uri.rawAuthority?.takeIf { door && uri.scheme != null }?.let { "${uri.scheme}://$it" }
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("cli.share_address.parse_door_url", failure)
        null
    }
}
