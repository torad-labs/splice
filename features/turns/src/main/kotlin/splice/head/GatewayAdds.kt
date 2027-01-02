// NEW: what splice adds to a request before it sends it, for `count_tokens` (docs/specs/harness.md, decision 15). A
// turn goes upstream carrying more than its client sent: the tools of the capabilities and modes offered after the
// client's own, a mode's text at the end of the system text, the calls splice answered earlier in the session put back
// where the model made them, and the texts the thread's capabilities placed in its first user message. An estimate of
// the client's bytes alone reads short by all of that, so a client sizing its window compacts too late. The harness
// says what it would add as things stand now, with nothing called, waited for or held, and the estimate counts it.
package splice.head

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.core.client.AGENT_HEADER
import splice.core.parse.AnthropicTurnBody
import splice.core.util.JsonWire
import splice.head.compact.SessionProjectLookup
import splice.head.port.HarnessRequest
import splice.head.port.HarnessRequests
import splice.head.port.HarnessShape
import splice.head.port.HarnessTurn
import splice.head.port.Held
import splice.head.port.TurnHarness
import java.nio.file.Path

internal class GatewayAdds(private val harness: TurnHarness?, private val folders: SessionProjectLookup) {
    private val requests = HarnessRequests()

    /** The UTF-8 bytes splice would add to [body], a `count_tokens` of [call]'s for [session], were it a turn sent
     *  now on [model]; 0 on a head with no harness and for a request it would add nothing to. */
    suspend fun bytes(call: ApplicationCall, body: AnthropicTurnBody, session: String?, model: String): Long {
        val harness = harness ?: return 0L
        val relay = RelayHeaders.of(call)
        val shape = HarnessShape(
            // A count is of the turn its client is about to send, which streams.
            streams = true,
            tools = body.typed.tools.isNotEmpty(),
            answered = body.typed.messages.any { it.role == ASSISTANT },
            workedFor = relay.workedFor,
            door = relay.door,
        )
        val parsed = body.copy(agentId = call.request.headers[AGENT_HEADER]?.takeIf(String::isNotBlank))
        val request = requests.of(parsed, session, call, model, shape)
        val adding = harness.adding(request, Counted(body.raw, folders))
        val tools = adding.sending?.let { size(it) - size(body.raw) } ?: 0L
        return tools.coerceAtLeast(0L) + adding.texts.sumOf { it.toByteArray().size.toLong() }
    }

    private fun size(body: JsonObject): Long = JsonWire.string(body).toByteArray().size.toLong()

    /** The turn a count stands for: its client's request as it came, never held, and saying nothing. */
    private class Counted(override val sending: JsonObject, private val folders: SessionProjectLookup) : HarnessTurn {
        override val id: String = ""
        override val holdable: Boolean = false

        override fun folder(session: String?): Path? = folders(session)

        override suspend fun hold(): Unit = Unit

        override fun says(message: String, color: String): Unit = Unit

        override fun saysUntilAnswered(message: String, color: String): Unit = Unit

        override suspend fun release(held: Held): Unit = Unit
    }
}

private const val ASSISTANT = "assistant"
