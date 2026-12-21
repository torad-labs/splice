package splice.http.relay

import io.ktor.server.application.ApplicationCall
import splice.core.server.HeadTurn
import splice.core.server.OutwardAsk
import splice.core.server.OutwardWay
import splice.http.RefusalVoice

/** The listener chooses the refusal format; the relay owns the exchange with the head or provider. */
public data class RelaySpeaker(val errors: RefusalVoice, val tag: String)

public interface HttpTurnRelay {
    public fun speaking(voice: RefusalVoice): HttpTurnRelay
    public suspend fun turn(call: ApplicationCall, turn: HeadTurn)
    public suspend fun outward(call: ApplicationCall, ask: OutwardAsk, way: OutwardWay)
}
