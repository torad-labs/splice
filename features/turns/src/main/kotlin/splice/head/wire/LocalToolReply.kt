package splice.head.wire

import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.json.JsonObject
import splice.core.failure.HeadVoice
import splice.core.model.UsageSizing
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.util.ElapsedClock
import splice.core.util.JsonWire
import splice.core.util.MonoClock
import splice.head.wire.observation.LocalFrameDelivery
import splice.head.wire.observation.LocalResponseDelivery
import splice.http.SseResponse

/** A local turn can finish without text, or ask the client for one of its own tools. */
public data class LocalTool(val id: String, val name: String, val input: JsonObject)

public fun interface LocalStep {
    public suspend operator fun invoke(): LocalTool?
}

/** Open the stream before waiting for a local event. Use the same block and terminal writers as upstream turns. */
public class LocalToolReply(private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs)) {
    private val emitters = SseEmitterFactory()
    private val wiring = TurnWiring()
    private val voice = HeadVoice("desktop", null).anyTurn
    private val usage = Usage(reported = UsageField.entries.toSet())

    public suspend fun answer(call: ApplicationCall, model: String, stream: Boolean, step: LocalStep) {
        val payload = wiring.usagePayloadBuilder(model, UsageSizing())
        if (stream) {
            call.respond(
                SseResponse { out ->
                    val write = LocalFrameDelivery(out, null, clock)
                    val terminal = emitters.create(write, model, payload, voice = voice)
                    emit(terminal, step)
                },
            )
        } else {
            val terminal = CollectingTerminal(model, payload, voice = voice)
            emit(terminal, step)
            call.respond(LocalResponseDelivery.terminal(terminal))
        }
    }

    private suspend fun emit(terminal: TurnTerminal, step: LocalStep) {
        try {
            terminal.ensureStarted()
            val tool = step()
            if (tool != null) {
                val block = terminal.openTool(tool.id, tool.name)
                terminal.inputJsonDelta(block, JsonWire.string(tool.input))
                terminal.closeAll()
            }
            terminal.emitTerminal(hasToolUse = tool != null, incomplete = false, usage = usage)
        } finally {
            if (!terminal.hasEnded) terminal.abandon()
        }
    }
}
