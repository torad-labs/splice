package splice.head.wire.direct

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DESKTOP_DOOR
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.TurnScope
import splice.head.GatewayIntent
import splice.head.GatewayTurn
import splice.head.surface.SurfaceBody
import splice.head.turn.MessagesHash

/** A direct provider has no head admission or HTTP round: bind the request and its wire to one decision. */
public class DirectToolSurface(
    internal val call: ApplicationCall,
    internal val turn: GatewayTurn,
    private val body: JsonObject,
    resolver: ToolSurfacePolicyResolver?,
) {
    private val intent = turn.read.intent ?: GatewayIntent(call.request.headers, body)
    private val asked = intent.session
    private val conflict = intent.ambiguous && intent.claims.any { resolver?.resolve(it) != null }
    private val active = asked?.let { resolver?.resolve(it) }

    /** A mode's session and its pooled bridge must agree even without a policy. */
    public val sessionHint: String? = intent.conversationId

    /** Only the authenticated main Desktop exchange can carry a signed follow-up for this client. */
    public val desktopInput: Boolean
        get() = turn.door == DESKTOP_DOOR && intent.main && asked != null

    /** The request as a re-send of it is recognised: its session and its messages. One with no session is never
     *  taken for a re-send. */
    internal val scope: TurnScope
        get() = TurnScope(
            sessionId = sessionHint,
            // DoorRelay already replaced the selector in body with the upstream model.
            messagesHash = sessionHint?.let { MessagesHash.of(body, turn.read.asked) },
        )

    public val auxiliary: Boolean get() = !intent.conversation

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
        return intent.main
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
