package splice.modeshost

import kotlinx.serialization.json.JsonObject
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.modes.api.FoundMode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeSession
import splice.modes.api.ModeStore

/** Unknown callers get no offers. If a call still arrives, the handler sees the same unknown, never a head. */
internal object ModeSessions {
    public fun caller(wire: String?): ModeCaller? = ModeCaller.entries.firstOrNull { it.wire == wire }

    fun answer(
        mode: FoundMode,
        tool: String,
        input: JsonObject,
        session: AgentSession,
        store: ModeStore,
    ): AgentToolAnswer {
        val call = ModeCall(tool, input, from(session), store)
        return when (val run = ModeFailure.run(mode.name) { mode.handler.answer(call) }) {
            is ModeRun.Threw -> AgentToolAnswer(run.said, error = true)
            is ModeRun.Done -> AgentToolAnswer(run.value.text, error = run.value is ModeAnswer.Error)
        }
    }

    public fun from(session: AgentSession): ModeSession =
        ModeSession(session.id, session.folder, session.head, session.model, caller(session.caller))
}
