package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonPrimitive
import splice.provider.antigravity.AgyPromptBudget

/** The HTTP door must see the overflow before it commits a streaming response. */
public sealed class DoorAgyDispatch {
    public data class Overflow(
        val bytes: Long,
        val limit: Long,
        val singleMessage: Boolean = false,
    ) : DoorAgyDispatch()

    public class Ready(internal val drive: Drive) : DoorAgyDispatch() {
        public suspend fun run(sink: DoorAgySink): DoorAgyTurnResult = drive(sink)
    }

    public fun interface Drive {
        public suspend operator fun invoke(sink: DoorAgySink): DoorAgyTurnResult
    }
}

/** Per-request routing and compaction context supplied to [AntigravityDoorEngine.withTurn]. */
public data class DoorTurnScope(
    val sessionHint: String? = null,
    val localTools: Set<String> = emptySet(),
    val compaction: Boolean = false,
    val auxiliary: Boolean = false,
)

/** Handles a plan while its ACP session is reserved. */
public fun interface DoorAgyResponder<T> {
    public suspend operator fun invoke(turn: DoorAgyDispatch): T
}

/** agy combines ACP text blocks into one user request before applying its byte cap.
 *  Images are separate payloads; tool schemas are served through the MCP bridge. */
internal class DoorPromptSize {
    private val budget = AgyPromptBudget()

    fun overflow(ask: DoorAgyAsk, fresh: Boolean): DoorAgyDispatch.Overflow? {
        val content = ask.latestUserContent ?: JsonPrimitive("")
        val prefix = if (fresh) ask.transcript.openingPrefix else null
        val bytes = budget.measureTextBytes(content, prefix)
        val limit = budget.limitBytes
        if (bytes <= limit) return null
        val nonHistoryPrefix = if (fresh) ask.transcript.systemOnlyPrefix else null
        val nonHistoryBytes = if (nonHistoryPrefix == prefix) {
            bytes
        } else {
            budget.measureTextBytes(content, nonHistoryPrefix)
        }
        return DoorAgyDispatch.Overflow(bytes, limit, singleMessage = nonHistoryBytes > limit)
    }
}
