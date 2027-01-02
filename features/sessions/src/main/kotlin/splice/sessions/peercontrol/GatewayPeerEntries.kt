// NEW: peers through the gateway. The rows of one machine's list, read as sessions on that machine: each peer or seat
// by its name, display name, seat, whether it is up and how it receives, and each plain Claude Code session by its
// name and session id. Only that is read. Anything else a row carries, a row with no usable name, and a plain session
// whose name may not be shown or whose id is not one, are left out, so nothing a machine says of its sessions reaches
// another machine's list unread.
//
// A device publishes these rows to its gateway, and a machine reads them back from the gateway's list.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.util.JsonScalars
import splice.share.client.RemotePeer
import splice.share.client.SESSION_SOURCE
import splice.share.client.SessionNames

/** Reads the rows of a machine's list of its sessions. */
internal class GatewayPeerEntries {
    private val names = Regex(LISTED_NAME_PATTERN)
    private val sessions = SessionNames()

    /** The sessions [rows] list, as sessions on [machine]. */
    fun of(machine: String, rows: JsonArray): List<RemotePeer> =
        rows.filterIsInstance<JsonObject>().mapNotNull { row ->
            if (JsonScalars.str(row, "source") == SESSION_SOURCE) session(machine, row) else peer(machine, row)
        }

    private fun peer(machine: String, row: JsonObject): RemotePeer? {
        val name = JsonScalars.str(row, "name")?.takeIf(names::matches) ?: return null
        return RemotePeer(
            name = name,
            machine = machine,
            displayName = JsonScalars.str(row, "displayName")?.takeIf(names::matches),
            seat = JsonScalars.str(row, "seat")?.takeIf(names::matches),
            alive = alive(row),
            transport = transport(row),
        )
    }

    private fun session(machine: String, row: JsonObject): RemotePeer? {
        val name = JsonScalars.str(row, "name")?.takeIf(sessions::safe) ?: return null
        val sessionId = JsonScalars.str(row, "sessionId")?.takeIf(sessions::id) ?: return null
        return RemotePeer(name, machine, alive = alive(row), transport = transport(row), sessionId = sessionId)
    }

    private fun alive(row: JsonObject): Boolean = (row["alive"] as? JsonPrimitive)?.booleanOrNull != false

    private fun transport(row: JsonObject): String? = JsonScalars.str(row, "transport")?.takeIf(names::matches)
}

// why: a peer, a seat and a transport are named as the local resolution names one: letters, digits, spaces and
// `._:-`, 128 at most, never an `@` or a quote.
private const val LISTED_NAME_PATTERN = "^[A-Za-z0-9][A-Za-z0-9 ._:-]{0,127}$"
