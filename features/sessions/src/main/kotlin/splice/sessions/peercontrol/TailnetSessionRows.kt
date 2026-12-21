// NEW: plain Claude Code sessions on the owner's other machines (docs/peers.md, "Sessions on your other machines";
// docs/specs/door-network.md decision 8, addendum of Dec 21, 2026). The share listener's `GET /peers` listed only this
// machine's peers and seats, so a plain Claude Code session (Claude Desktop's Code tab among them), which is neither,
// was invisible to the owner's other machines although a local send reaches it. Each such session of the registry is
// now listed too: by its session name, which is free text, with its session id, which a message to it names. Only what
// a caller may address it by goes out, never its socket, pid, registry path or working folder. A stand-in record
// (`spliceStandIn`) is never one: splice's registry read skips it, so no other machine's session is listed back.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.share.client.SESSION_SOURCE
import splice.share.client.SessionNames

/** The plain Claude Code sessions of [registry] that the share listener's `GET /peers` lists beside the peers and
 *  seats. */
internal class TailnetSessionRows(private val registry: SessionSource) {
    private val sessions = SessionNames()

    /** Each live registry session that a message reaches by its id here, and that no row of [listed] (this machine's
     *  peers and seats, as the management list describes them) stands for already: by the name it is shown by, its
     *  session id, `alive`, transport `native` and `source: "session"`. One reaches it when it has a messaging socket
     *  of its own and a well-formed id no other live record shares. */
    fun rows(listed: List<JsonObject>): List<JsonObject> {
        val live = registry.read().filter { it.availability != SessionAvailability.GONE }
        val ids = live.groupingBy { it.sessionId }.eachCount()
        val sockets = live.groupingBy { it.process.messagingSocketPath }.eachCount()
        val shownIds = listed.mapNotNullTo(HashSet()) { JsonScalars.str(it, "sessionId") }
        val shownSockets = listed.mapNotNullTo(HashSet()) { JsonScalars.str(it, "socket") }
        return live
            .filter { record -> reachable(record, ids, sockets) }
            .filterNot { it.sessionId in shownIds || it.process.messagingSocketPath in shownSockets }
            .map(::row)
    }

    /** Whether a send by [record]'s id resolves to it alone: a well-formed id and a socket, each its own. */
    private fun reachable(record: SessionRecord, ids: Map<String?, Int>, sockets: Map<String?, Int>): Boolean {
        val id = record.sessionId
        val socket = record.process.messagingSocketPath
        return id != null && sessions.id(id) && socket != null && ids[id] == 1 && sockets[socket] == 1
    }

    private fun row(record: SessionRecord): JsonObject {
        val id = checkNotNull(record.sessionId)
        return buildJsonObject {
            put("name", sessions.shown(record.name, id))
            put("sessionId", id)
            put("alive", true)
            put("transport", NATIVE_TRANSPORT)
            put("source", SESSION_SOURCE)
        }
    }
}

// why: how a plain Claude Code session receives: its own inbox socket, as a native-inbox peer's does.
private const val NATIVE_TRANSPORT = "native"
