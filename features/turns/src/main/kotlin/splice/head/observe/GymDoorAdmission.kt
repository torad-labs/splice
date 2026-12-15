package splice.head.observe

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import splice.core.turn.GymRequestObservation
import splice.head.GatewayTurns

/** Only the local control listener plants this capability, never the share, team or direct-head routes. */
public fun interface GymDoorAdmission {
    public fun admit(session: String, credentials: ObservedCredentials): GymRequestObservation?
}

public object GymDoor {
    private val local = AttributeKey<GymDoorAdmission>("localGym")
    private val bodySession = AttributeKey<String>("gymBodySession")

    public fun local(call: ApplicationCall, admission: GymDoorAdmission) {
        call.attributes.put(local, admission)
    }

    internal fun parsed(call: ApplicationCall, session: String?) {
        if (call.attributes.contains(local) && session != null) call.attributes.put(bodySession, session)
    }

    internal fun begin(call: ApplicationCall, session: String?): GymRequestObservation? {
        val admission = call.attributes.getOrNull(local) ?: return null
        if (session == null || session != call.attributes.getOrNull(bodySession)) return null
        val gateway = GatewayTurns.of(call)
        val localDoor = gateway?.door == splice.core.turn.TERMINAL_DOOR && gateway.listener.servedTurn == null
        return if (localDoor) admission.admit(session, ObservedCredentials(call.request.headers)) else null
    }
}
