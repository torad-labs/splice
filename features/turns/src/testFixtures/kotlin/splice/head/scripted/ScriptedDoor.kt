// NEW: gateway-only, slice a. The gateway's door as the scripted harness stands it up: a loopback listener the
// fixture owns, which hands each turn to a ProviderRuntime the way DoorRelay does. It reads the body once, asks for the
// provider's own model id, and gives the runtime the turn with the door it came through and what the door read of it
// (GatewayTurn). The call keeps every header the client sent, its key included: the runtime must leave that key here.
// In front of it stands the ingress guard the gateway's listener has (ControlGuard's HeapIngress), which charges each
// body to the heap and answers one past the size limit in splice's own voice, before any route.
//
// It is the door's relay and nothing else of the door. Who may come in (DoorCaller's keys), which provider a model
// picks (DoorRouting) and the windows a caller's sessions hold (DoorAppWindows) are the gateway's own, proven against
// the real door in :app (DesktopDoorWindowTest and its neighbours); a scripted head serves one provider and one model.
package splice.head.scripted

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.client.ActiveHistory
import splice.core.failure.HeadVoice
import splice.core.pool.PREFERRED_UPSTREAM_HEADER
import splice.core.turn.SERVED_TURN_HEADER
import splice.core.turn.TERMINAL_DOOR
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.head.GatewayIntent
import splice.head.GatewayRead
import splice.head.GatewayTurn
import splice.head.HeadDeps
import splice.head.ListenerSays
import splice.head.ProviderRuntime
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress

/** How long the door's listener may take to stop once its runtime has closed. */
private const val DOOR_STOP_GRACE_MS = 100L
private const val DOOR_STOP_TIMEOUT_MS = 2_000L

private const val MODEL_FIELD = "model"

/** What the door answers a body it cannot route, as the gateway's own door does (DoorBody). */
private const val NOT_AN_OBJECT =
    """{"type":"error","error":{"type":"invalid_request_error","message":"the request body is not a JSON object"}}"""

/**
 * The loopback door in front of one [runtime], whose heap and size limit are [deps]'s. [discoveryPrefix] is what the
 * client's model name carries before the provider's own id, which the door takes off as DoorRouting resolves a door
 * model to its provider's.
 */
internal class ScriptedDoor(
    private val runtime: ProviderRuntime,
    deps: HeadDeps,
    private val discoveryPrefix: String,
) {
    @Volatile
    private var server: EmbeddedServer<NettyApplicationEngine, *>? = null

    /** The gateway listener's guard, which is no provider's: what it refuses before a route it says as splice. */
    private val ingress = HeapIngress(
        deps.seams.requestMaterializationGate.heap,
        deps.policy.maxRequestBytes,
        AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
        bodies = deps.seams.requestMaterializationGate.heap.requests,
    )

    /** The port the door listens on, 0 while it is stopped. A gateway's port does not move while it serves. */
    @Volatile
    var port: Int = 0
        private set

    suspend fun start() {
        val engine = embeddedServer(
            Netty,
            configure = {
                connector {
                    host = "127.0.0.1"
                    port = 0
                }
                channelPipelineConfig = { pipeline -> ingress.install(pipeline) }
            },
        ) {
            ingress.install(this)
            routing {
                post("/v1/messages") { relay(call) }
                post("/v1/messages/count_tokens") { count(call) }
            }
        }
        engine.start(wait = false)
        port = engine.engine.resolvedConnectors().single().port
        server = engine
    }

    fun stop() {
        server?.stop(DOOR_STOP_GRACE_MS, DOOR_STOP_TIMEOUT_MS)
        server = null
        port = 0
    }

    /** [call]'s turn, handed to the runtime as the terminal's `claude` at the gateway's door hands one (DoorRelay). */
    private suspend fun relay(call: ApplicationCall) {
        val turn = turn(call) ?: return
        runtime.serve(call, turn)
    }

    /** [call]'s token count, which the runtime scales as it does a turn's. */
    private suspend fun count(call: ApplicationCall) {
        val turn = turn(call) ?: return
        runtime.countTokens(call, turn)
    }

    /** What a team's listener in front of this door says of [call]'s turn. A test stands in for that listener with
     *  the two headers a head's relay used to carry it in: the id the listener's ledger names the turn by, and the
     *  upstream its person prefers. The gateway itself takes neither from a header (TeamTurnMeta). */
    private fun relayed(call: ApplicationCall): ListenerSays = ListenerSays(
        preferredUpstream = call.request.headers[PREFERRED_UPSTREAM_HEADER],
        servedTurn = call.request.headers[SERVED_TURN_HEADER],
    )

    /** What the door read of [call]'s body, or null once it has answered that the body is no JSON object. */
    private suspend fun turn(call: ApplicationCall): GatewayTurn? {
        val request = JsonScalars.objectOrNull(Json, call.receiveText())
        if (request == null) {
            call.respondText(NOT_AN_OBJECT, ContentType.Application.Json, HttpStatusCode.BadRequest)
            return null
        }
        val asked = JsonScalars.str(request, MODEL_FIELD).orEmpty()
        val asking = JsonObject(
            ActiveHistory().project(request) + (MODEL_FIELD to JsonPrimitive(asked.removePrefix(discoveryPrefix))),
        )
        val read = GatewayRead(asked = asked, request = asking, intent = GatewayIntent(call.request.headers, request))
        val says = relayed(call)
        return GatewayTurn(JsonWire.bytes(asking), TERMINAL_DOOR, clientWindow = null, listener = says, read = read)
    }
}
