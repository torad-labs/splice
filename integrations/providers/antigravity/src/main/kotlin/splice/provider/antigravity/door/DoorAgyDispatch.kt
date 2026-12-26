package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.util.JsonScalars
import splice.provider.antigravity.PromptBlocks

/** The HTTP door must see the overflow before it commits a streaming response. */
public sealed class DoorAgyDispatch {
    public data class Overflow(val bytes: Long, val limit: Long) : DoorAgyDispatch()

    public class Ready(internal val drive: Drive) : DoorAgyDispatch() {
        public suspend fun run(sink: DoorAgySink): DoorAgyTurnResult = drive(sink)
    }

    public fun interface Drive {
        public suspend operator fun invoke(sink: DoorAgySink): DoorAgyTurnResult
    }
}

/** Handles a plan while its ACP session is reserved. */
public fun interface DoorAgyResponder<T> {
    public suspend operator fun invoke(turn: DoorAgyDispatch): T
}

/** agy combines ACP text blocks into one user request before applying its byte cap.
 *  Images are separate payloads; tool schemas are served through the MCP bridge. */
internal class DoorPromptSize {
    private val textBlocks = PromptBlocks(images = false)

    fun overflow(ask: DoorAgyAsk, fresh: Boolean): DoorAgyDispatch.Overflow? {
        val prefix = if (fresh) ask.transcript.openingPrefix else null
        val blocks = textBlocks.of(ask.latestUserContent ?: JsonPrimitive(""), prefix)
        val textBytes = blocks.sumOf { block ->
            JsonScalars.str(block.jsonObject, ASK_TEXT).orEmpty().encodeToByteArray().size.toLong()
        }
        val bytes = textBytes + (blocks.size - 1).coerceAtLeast(0)
        return if (bytes > PROMPT_BYTES) DoorAgyDispatch.Overflow(bytes, PROMPT_BYTES) else null
    }
}

// why: agy clips its wrapped USER_REQUEST at 192,000 bytes. The Desktop ACP envelope
// (tags and environment) occupied 418–420 bytes in the captured sessions.
private const val PROMPT_BYTES = 192_000L - 420L
