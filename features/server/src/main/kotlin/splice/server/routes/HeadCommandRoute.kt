// NEW: server mode (docs/specs/server-mode.md, F1 and F9), split from ServerListener (#791). A served command's own
// routes on the listener: `GET /<command>/launch`, what a laptop's launch of it needs, and `ANY /<command>/v1/...`,
// relayed to its head on loopback with this machine's turn key in place of the person's key, on a path spelled back
// from the segments the listener judged (RequestPaths). A `POST /<command>/v1/messages` is a turn: it takes one of its
// person's slots, or is refused, and leaves its row in the ledger however it ends. One from a laptop older than the
// minimum client is its head's to answer in the conversation, or is refused with the status the operator set, and
// takes no slot (ClientMinimum). The head sends its provider the caller's headers `forward_headers` names, never one
// holding a key this server issued (ProviderBound).
package splice.server.routes

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import splice.core.pool.PREFERRED_UPSTREAM_HEADER
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.ON_BEHALF_OF_HEADER
import splice.server.caller.TurnIdentity
import splice.server.client.ClientMinimum
import splice.server.ledger.ROUTE_MESSAGES
import splice.server.path.RequestPaths
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.relay.HeadCommand
import splice.server.relay.ProviderBound
import splice.server.relay.ServedCommand
import splice.server.relay.TurnAdmission
import splice.server.relay.WatchedRelay
import splice.server.routing.ServerTurnPaths
import splice.share.relay.HeadTurn
import splice.share.server.HEAD_API_ROOT
import splice.share.server.HEAD_LAUNCH_ROUTE
import splice.share.server.ShareCatalog
import splice.share.server.SharedHead
import kotlin.time.Duration

/** What a command's routes are served with: the listener's [voice] and [catalog] of heads, its [admission] of turns
 *  and their [watched] relay, the [minimum] client, the [keepalive] a streamed turn is kept alive at, and how long a
 *  streamed answer may fall silent after its first word before the relay ends it ([streamIdleMs], `[server]
 *  stream_idle_seconds`, #791; 0: however long). */
internal data class HeadRouting(
    val voice: RefusalVoice,
    val catalog: ShareCatalog,
    val admission: TurnAdmission,
    val watched: WatchedRelay,
    val minimum: ClientMinimum,
    val keepalive: Duration?,
    val streamIdleMs: Long = 0L,
)

internal class HeadCommandRoute(private val parts: ServerParts, private val routing: HeadRouting, log: LogSink) {
    private val paths = RequestPaths()
    private val bound = ProviderBound(parts.keys, log)

    /** [rest] for the resolved [head], asked by [key]'s person: its turns or its launch. */
    suspend fun answer(call: ApplicationCall, key: ServerKey, head: SharedHead, rest: List<String>) {
        when {
            rest.firstOrNull() == HEAD_API_ROOT -> relayed(call, key, head, rest)
            rest == listOf(HEAD_LAUNCH_ROUTE) && call.request.httpMethod == HttpMethod.Get ->
                routing.catalog.launch(call, head)
            else -> routing.voice.refuse(call, HttpStatus.NOT_FOUND, "no such path on ${parts.heads.machine}")
        }
    }

    /** Relays [path] to [head] for [key]'s person: a turn through admission, an older laptop's turn and every other
     *  request with no slot. */
    private suspend fun relayed(call: ApplicationCall, key: ServerKey, head: SharedHead, path: List<String>) {
        val isTurn = ServerTurnPaths.messages(call, path)
        val minimum = routing.minimum
        val told = if (isTurn) minimum.told(call, TurnIdentity.of(call, key).person) else null
        if (told != null && refusesUpgrade(call, key, HeadCommand(head), told)) return
        if (!isTurn || told != null) {
            if (!head.running()) return routing.catalog.notRunning(call, head)
            val asked = headTurn(call, key, head, path, told?.let(minimum::notice).orEmpty())
            routing.watched.turn(call, slot = null) { parts.carriers.relay.turn(call, asked) }
            return
        }
        routing.admission.served(call, key, HeadCommand(head), ROUTE_MESSAGES) { turn ->
            val asked = headTurn(call, key, head, path, mapOf(parts.books.turns.named(turn)))
            parts.carriers.relay.turn(call, asked)
        }
    }

    private suspend fun refusesUpgrade(
        call: ApplicationCall,
        key: ServerKey,
        command: ServedCommand,
        told: String,
    ): Boolean {
        val admission = routing.admission
        val denied = if (key.service == null) false else admission.refusesAccess(call, key, command)
        return denied || admission.refusesNotice(call, key, command) ||
            routing.minimum.refused(call, routing.voice, told)
    }

    /** [path] as [head] is handed it for the effective person, with [named] beside the upstream they prefer. */
    private fun headTurn(
        call: ApplicationCall,
        key: ServerKey,
        head: SharedHead,
        path: List<String>,
        named: Map<String, String>,
    ): HeadTurn {
        val preferred = parts.people.of(TurnIdentity.of(call, key).person).preferred
        val chosen = listOfNotNull(preferred?.let { PREFERRED_UPSTREAM_HEADER to it }).toMap()
        // The head sends its provider the headers `forward_headers` names, and knows none of this server's keys.
        val held = if (key.service == null) {
            bound.keyed(call, parts.upstreams.forwarded(head.key))
        } else {
            bound.withheld(call)
        }
        val spelled = paths.spell(path) + bound.query(paths.query(call))
        return HeadTurn(
            head,
            spelled,
            chosen + named,
            routing.keepalive,
            held + ON_BEHALF_OF_HEADER,
            routing.streamIdleMs,
        )
    }
}
