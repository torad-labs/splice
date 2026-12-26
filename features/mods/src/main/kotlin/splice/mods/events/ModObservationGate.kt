package splice.mods.events

import splice.core.turn.TurnObservation
import splice.head.observe.ObservedCredentials
import splice.head.observe.ObservedTurnFacts
import splice.head.observe.TurnObservers
import splice.mods.sessions.ModSessionTracker

/** An empty roster skips mod projection and history; admission still joins owned launches for session rows. */
public class ModObservationGate(
    private val sessions: ModSessionTracker,
    private val turns: TurnObservers,
) : TurnObservers by turns {
    override val observingTurns: Boolean get() = sessions.admitting && turns.observingTurns

    override fun begin(facts: ObservedTurnFacts): TurnObservation? =
        if (sessions.admitting) turns.begin(facts) else null

    override fun begin(facts: ObservedTurnFacts, credentials: ObservedCredentials): TurnObservation? =
        if (sessions.admitting) turns.begin(facts, credentials) else null
}
