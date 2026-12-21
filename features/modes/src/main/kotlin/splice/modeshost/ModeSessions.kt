package splice.modeshost

import splice.harness.agent.AgentSession
import splice.modes.api.ModeCaller
import splice.modes.api.ModeSession

/** Unknown callers get no offers. If a call still arrives, the handler sees the same unknown, never a head. */
internal object ModeSessions {
    public fun caller(wire: String?): ModeCaller? = ModeCaller.entries.firstOrNull { it.wire == wire }

    public fun from(session: AgentSession): ModeSession =
        ModeSession(session.id, session.folder, session.head, session.model, caller(session.caller))
}
