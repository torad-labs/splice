// NEW: desktop-remote-door (docs/specs/door-network.md, decision 6). The relay Claude (Splice) reaches another
// machine's door through, on the control port beside this machine's own door:
//
//   POST /remote-door/v1/messages[?beta=true]              a turn
//   POST /remote-door/v1/messages/count_tokens[?beta=true] a count
//   GET  /remote-door/v1/models[?limit=&after_id=]         that door's models, as discovery reads them
//
// Claude Desktop takes an http gateway address on loopback alone, and a machine's door on the network answers over
// http, so `splice desktop on --door` points Claude (Splice) here. A request presents Desktop's own key, as at the
// door, and nothing else opens the relay. It goes to the door `splice desktop` records, at the same path under it,
// with every header Desktop sent but its key, and the fixed bearer `splice-lan` in its place: the other machine admits
// this one by where it is and reads no key (door-network, decision 2), so no key of this machine's leaves it. The
// answer comes back as that door gives it, a stream as it arrives. While Desktop is off, or on this machine's own door,
// the relay refuses with nothing sent.
package splice.desktop

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import splice.client.desktop.APP_MODE_HEADER
import splice.client.desktop.DesktopAppWindow
import splice.core.config.Knob
import splice.core.server.OutwardAsk
import splice.core.server.OutwardHeaders
import splice.core.server.OutwardServer
import splice.core.server.OutwardWay
import splice.core.topology.SHARE_NODE_TOKEN
import splice.core.weights.REQUESTED_MODEL_HEADER
import splice.desktop.record.CONFIG_REVISION_HEADER
import splice.desktop.record.DesktopRecords
import splice.http.CappedBodies
import splice.http.relay.HttpTurnRelay
import java.net.URI

public class RemoteDoorRelay(
    private val caller: DesktopCaller,
    private val records: DesktopRecords,
    private val relay: HttpTurnRelay,
) {
    private val app = DesktopAppWindow()

    /** The headers Desktop presents its key in. */
    private val keyHeaders = setOf(HttpHeaders.Authorization.lowercase(), DOOR_API_KEY_HEADER)

    /** [call], from Claude (Splice), sent on to the door it is on, and that door's answer given back. */
    public suspend fun answer(call: ApplicationCall) {
        val headers = call.request.headers
        val presented = headers[HttpHeaders.Authorization] ?: headers[DOOR_API_KEY_HEADER]?.let { "Bearer $it" }
        if (!caller.presents(presented)) return caller.voice.refuse(call, DOOR_REFUSAL_STATUS, NO_DOOR_KEY)
        closed(call)?.let { return caller.voice.refuse(call, DOOR_REFUSAL_STATUS, it) }
        val remote = records.get().remoteDoor ?: return caller.voice.refuse(call, DOOR_REFUSAL_STATUS, NOT_REMOTE)
        if (app.app(headers[APP_MODE_HEADER])) caller.appSeen(headers[CONFIG_REVISION_HEADER])
        val body = if (call.request.httpMethod == HttpMethod.Post) {
            // Knob defaults, as a provider reads a body under them: the other machine applies its own limits too.
            val cap = Knob.MAX_REQUEST_BYTES.count().toInt()
            CappedBodies(caller.voice).read(call, cap, Knob.REQUEST_READ_TIMEOUT_MS.count()) ?: return
        } else {
            ByteArray(0)
        }
        val target = URI.create(remote.url.trimEnd('/') + call.request.uri.removePrefix(REMOTE_DOOR_PATH))
        // Of Desktop's own headers its key never rides on (the share relay holds those two back as well).
        val carried = headers.names().map { it.lowercase() }.toSet() - keyHeaders
        val own = mapOf(HttpHeaders.Authorization to "Bearer $SHARE_NODE_TOKEN")
        val ask = OutwardAsk(body, OutwardHeaders(carried, own))
        relay.outward(call, ask, OneDoor(OutwardServer(target, "${remote.machine}'s door")))
    }

    /** Why [call] goes nowhere. One that names its weights is no exception: the other machine's splice may be too old to
     *  check them, and nothing here could tell. */
    private fun closed(call: ApplicationCall): String? =
        caller.closed() ?: NO_PIN.takeIf { REQUESTED_MODEL_HEADER in call.request.headers }
}

/** The one door a relayed request is asked of. */
private class OneDoor(private val door: OutwardServer) : OutwardWay {
    private var asked = false

    override fun next(): OutwardServer? = door.takeUnless { asked }.also { asked = true }

    override fun noneTook(): String =
        "${door.name} at ${door.target.authority} took no connection; share mode is removed, so a machine that " +
            "has upgraded no longer answers there, and a device key made on it replaces this door"
}

/** Where the relay to another machine's door is answered on the control port. */
public const val REMOTE_DOOR_PATH: String = "/remote-door"

private const val NO_PIN = "another machine's door cannot be asked for an answer by named weights"

// What the relay says while Claude (Splice) is on this machine's own door.
private const val NOT_REMOTE = "Claude (Splice) is on this machine's own door, not another machine's; " +
    "`splice desktop on --door <address>` puts it on one"
