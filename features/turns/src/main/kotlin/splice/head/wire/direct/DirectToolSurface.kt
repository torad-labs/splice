package splice.head.wire.direct

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.client.AGENT_HEADER
import splice.core.client.ClientVersionParser
import splice.core.client.SESSION_HEADER
import splice.core.parse.AnthropicParse
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DESKTOP_DOOR
import splice.core.turn.GATHERS_FOR_HEADER
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.TurnScope
import splice.core.util.JsonScalars
import splice.core.wire.AutoModeReviewMarker
import splice.head.GatewayTurn
import splice.head.surface.SurfaceBody
import splice.head.turn.MessagesHash

private val sideInstruction = Regex(
    """(?im)^\s*(?:Write a short summary label describing what these tool calls|""" +
        """Generate a (?:short|concise|brief)[^\n]{0,80}title [^\n]{0,80}(?:session|conversation|chat)\b)""",
)

/** A direct provider has no head admission or HTTP round: bind the request and its wire to one decision. */
public class DirectToolSurface(
    internal val call: ApplicationCall,
    internal val turn: GatewayTurn,
    private val body: JsonObject,
    resolver: ToolSurfacePolicyResolver?,
) {
    private val header = call.request.headers[SESSION_HEADER]
    private val session = AnthropicParse.sessionId(body)
    private val asked = session ?: header?.takeIf(String::isNotBlank)
    private val policy = asked?.let { resolver?.resolve(it) }
    private val other = header?.takeIf { it.isNotBlank() && it != asked }
    private val conflict = other != null && (policy != null || resolver?.resolve(other) != null)
    private val active = if (conflict) null else policy

    /** A mode's session and its pooled bridge must agree even without a policy. */
    public val sessionHint: String? = asked

    /** Only the authenticated main Desktop exchange can carry a signed follow-up for this client. */
    public val desktopInput: Boolean
        get() = turn.door == DESKTOP_DOOR && other == null && !asked.isNullOrBlank() &&
            call.request.headers[AGENT_HEADER].isNullOrBlank() && !auxiliary

    /** The request as a re-send of it is recognised: its session and its messages. One with no session is never
     *  taken for a re-send. */
    internal val scope: TurnScope
        get() = TurnScope(sessionId = asked, messagesHash = asked?.let { MessagesHash.of(dialogue()) })

    /** Desktop drops environment notes when it retries without streaming. Keep every speaker block
     * byte for byte, including corrections and tool IDs. Never modify the request the provider receives. */
    private fun dialogue(): JsonObject {
        val entries = body["messages"] as? JsonArray ?: return body
        val spoken = entries.filterNot { JsonScalars.str(it as? JsonObject, "role") == "system" }
        return JsonObject(mapOf("messages" to JsonArray(spoken)))
    }

    public val auxiliary: Boolean
        get() = !call.request.headers[GATHERS_FOR_HEADER].isNullOrBlank() ||
            AutoModeReviewMarker.matchesRequest(body) ||
            sideQuestion()

    // A normal Claude Code conversation can also have every tool disabled.
    private fun sideQuestion(): Boolean {
        if (!(body["tools"] as? JsonArray).isNullOrEmpty()) return false
        if (ClientVersionParser().fromUserAgent(call.request.headers[HttpHeaders.UserAgent]) == null) return false
        val system = body["system"]
        val instruction = if (system is JsonArray) {
            system.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
        } else {
            JsonScalars.strOrEmpty(system)
        }
        return sideInstruction.containsMatchIn(instruction)
    }

    public suspend fun prepare(model: String, modes: DirectModes?): DirectOffer {
        if (conflict) return DirectOffer.Refused("Conflicting sessions for a tool-surface policy")
        val admitted = shape(DirectOffer.Ready(body), active)
        if (modes == null || asked == null) return admitted
        if (admitted !is DirectOffer.Ready || !eligible(admitted.request)) return admitted
        val offered = modes.offer(asked, model, admitted.request, active?.policy)
        // A hook can replace the body. Keep the original admission metrics, as on HTTP rounds.
        return if (offered is DirectOffer.Ready && offered.request !== admitted.request) {
            shape(offered, active?.copy(events = null))
        } else {
            offered
        }
    }

    private fun eligible(request: JsonObject): Boolean {
        if (turn.door != DESKTOP_DOOR || (request["tools"] as? JsonArray).isNullOrEmpty()) return false
        return call.request.headers[GATHERS_FOR_HEADER].isNullOrBlank() && !AutoModeReviewMarker.matchesRequest(request)
    }

    private fun shape(offer: DirectOffer.Ready, surface: ActiveToolSurface?): DirectOffer =
        when (val shaped = surface?.shapeAnthropicRequest(offer.request)) {
            null -> offer
            is ToolShapeOutcome.Refused -> DirectOffer.Refused(shaped.reason)
            is ToolShapeOutcome.Shaped ->
                offer.copy(request = SurfaceBody.declarations(shaped.request, surface.policy))
        }

    public suspend fun serve(direct: DirectAnthropicTurn, model: String, stream: Boolean, drive: DirectTurnDrive) {
        val guarded = active?.let { GuardedDrive(it, drive) } ?: drive
        direct.serve(this, model, stream, guarded)
    }
}
