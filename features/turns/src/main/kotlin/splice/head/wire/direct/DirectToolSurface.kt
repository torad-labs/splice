package splice.head.wire.direct

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.core.client.SESSION_HEADER
import splice.core.parse.AnthropicParse
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfacePolicyResolver
import splice.head.GatewayTurn
import splice.head.surface.SurfaceBody

/** A direct provider has no head admission or HTTP round: bind the request and its wire to one decision. */
public class DirectToolSurface(
    private val call: ApplicationCall,
    private val turn: GatewayTurn,
    body: JsonObject,
    resolver: ToolSurfacePolicyResolver?,
) {
    private val header = call.request.headers[SESSION_HEADER]
    private val session = AnthropicParse.sessionId(body)
    private val asked = session ?: header?.takeIf(String::isNotBlank)
    private val policy = asked?.let { resolver?.resolve(it) }
    private val other = header?.takeIf { it.isNotBlank() && it != asked }
    private val conflict = other != null && (policy != null || resolver?.resolve(other) != null)
    private val active = if (conflict) null else policy

    /** Keep the existing provider hint on unbound calls. A bound session must use its own tool bridge. */
    public val sessionHint: String? = if (policy == null) header else asked

    public val shape: ToolShapeOutcome? = when {
        conflict -> ToolShapeOutcome.Refused("Conflicting sessions for a tool-surface policy", 0, 0)
        active == null -> null
        else -> when (val shaped = active.shapeAnthropicRequest(body)) {
            is ToolShapeOutcome.Refused -> shaped
            is ToolShapeOutcome.Shaped -> shaped.copy(request = SurfaceBody.declarations(shaped.request, active.policy))
        }
    }

    public suspend fun serve(direct: DirectAnthropicTurn, model: String, stream: Boolean, drive: DirectTurnDrive) {
        val guarded = active?.let { GuardedDrive(it, drive) } ?: drive
        direct.serve(call, model, stream, turn) { wire -> guarded(wire) }
    }
}
