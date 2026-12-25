// NEW: V4-160 — the messages a page has made and the numbers they took, split out of PageAssembly so the assembly only
// reads records and this owns turning what they said into numbered, redacted messages.
package splice.client.transcript

import kotlinx.serialization.json.JsonObject
import splice.core.session.transcript.KIND_INTERRUPTED
import splice.core.session.transcript.TranscriptMessage
import splice.core.session.transcript.TranscriptRole
import splice.core.session.transcript.TranscriptSource
import splice.core.session.transcript.TranscriptToolUse
import splice.core.util.JsonScalars

/** One tool call the client recorded inside an assistant message. */
internal data class RecordedCall(val id: String?, val name: String, val input: String)

/** An assistant message still being read: the client writes one message across several records. */
internal class PendingAssistant(val id: String?, val ts: Long?, val at: Long) {
    /** The model the client recorded on the message, the first record that names one. */
    var model: String? = null
    val texts = mutableListOf<String>()
    val calls = mutableListOf<RecordedCall>()

    /** The text of the message's thinking blocks, in the order the client wrote them. */
    private val thoughts = mutableListOf<String>()

    /** Takes a text or thinking block of the message; its calls are read by the assembly, which knows their tools. */
    fun read(block: JsonObject) {
        when (JsonScalars.str(block, "type")) {
            "text" -> JsonScalars.str(block, "text")
                ?.takeUnless { it.trim() == THINKING_STAND_IN }
                ?.let(texts::add)
            // Thinking is the model's working, not its output: it rides on the reply's first message, never in its
            // text, so the conversation shows what it said. Signatures and redacted_thinking are never read.
            "thinking" -> JsonScalars.str(block, "thinking")
                ?.takeUnless { it.isBlank() || it.trim() == THINKING_STAND_IN }
                ?.let(thoughts::add)
            else -> Unit
        }
    }

    /** The message's text blocks as one text, in the order the client wrote them. */
    fun joined(): String = texts.joinToString("\n\n")

    /** The message's thinking as one text, joined as its text is; null when it had none. */
    fun thought(): String? = thoughts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
}

/** The messages one page has made. [byOffset]: a message is numbered by where its record starts in the file, the offset
 *  times [PER_RECORD] plus its place among the messages that record made, so pages read from either end never repeat or
 *  reorder an index; otherwise by the next index in order. */
internal class MessageLedger(
    firstIndex: Long,
    private val redaction: TranscriptRedaction,
    private val byOffset: Boolean,
) {
    private val messages = mutableListOf<TranscriptMessage>()
    private val toolNames = HashMap<String, String>()
    private val offsets = OffsetNumbering()

    var nextIndex: Long = firstIndex
        private set

    val size: Int get() = messages.size

    fun all(): List<TranscriptMessage> = messages

    /** Completed messages only, handed over and forgotten. */
    fun drain(): List<TranscriptMessage> = messages.toList().also { messages.clear() }

    fun rememberTool(id: String, name: String) {
        toolNames[id] = name
    }

    fun text(at: Long, role: TranscriptRole, ts: Long?, text: String) {
        messages += TranscriptMessage(place(at), role, ts, redaction.shown(text))
    }

    /** An API error the client recorded, and the [model] it recorded it for, when it named one. */
    fun failed(at: Long, ts: Long?, text: String, model: String?) {
        val source = TranscriptSource(model = model)
        messages += TranscriptMessage(place(at), TranscriptRole.SYSTEM, ts, redaction.shown(text), source = source)
    }

    /** The summary Claude Code writes when it compacts the conversation: a system line, marked as one. */
    fun compaction(at: Long, ts: Long?, text: String) {
        val source = TranscriptSource(compact = true)
        messages += TranscriptMessage(place(at), TranscriptRole.SYSTEM, ts, redaction.shown(text), source = source)
    }

    /** A message another session sent, under the name it sends as. */
    fun received(at: Long, ts: Long?, from: String, text: String) {
        val source = TranscriptSource(from = from)
        messages += TranscriptMessage(place(at), TranscriptRole.PEER, ts, redaction.shown(text), source = source)
    }

    /** The marker Claude Code writes when the person stops a turn or refuses a tool call. */
    fun interrupted(at: Long, ts: Long?, text: String) {
        val source = TranscriptSource(kind = KIND_INTERRUPTED)
        messages += TranscriptMessage(place(at), TranscriptRole.SYSTEM, ts, redaction.shown(text), source = source)
    }

    fun toolResult(at: Long, ts: Long?, text: String, toolUseId: String?) {
        messages += TranscriptMessage(
            place(at),
            TranscriptRole.TOOL,
            ts,
            redaction.shown(text),
            toolUse = TranscriptToolUse(toolUseId?.let(toolNames::get), result = true, id = toolUseId),
        )
    }

    /** A finished assistant message: its text as one message, then one per recorded call, all at its first record. The
     *  first of them carries the message's thinking, the rest do not: a page that holds any of a reply holds all of it,
     *  so its first message is on the page with the rest. */
    fun assistant(done: PendingAssistant) {
        val written = TranscriptSource(model = done.model)
        var source = written.copy(thinking = done.thought()?.let(redaction::shown))
        if (done.texts.isNotEmpty()) {
            val text = redaction.shown(done.joined())
            messages += TranscriptMessage(
                place(done.at),
                TranscriptRole.ASSISTANT,
                done.ts,
                text,
                messageId = done.id,
                source = source,
            )
            source = written
        }
        for (call in done.calls) {
            messages += TranscriptMessage(
                place(done.at),
                TranscriptRole.ASSISTANT,
                done.ts,
                redaction.shown(call.input),
                toolUse = TranscriptToolUse(call.name, result = false, id = call.id),
                messageId = done.id,
                source = source,
            )
            source = written
        }
    }

    private fun place(from: Long): Long {
        val index = if (byOffset) offsets.indexOf(from) else nextIndex
        nextIndex += 1
        return index
    }
}

/** Numbers messages by where their record starts in the file: the offset times [PER_RECORD] plus the message's place
 *  among the messages that same record made. */
private class OffsetNumbering {
    private var sameAt = -1L
    private var lastAt = -1L

    fun indexOf(from: Long): Long {
        sameAt = if (from == lastAt) sameAt + 1 else 0
        lastAt = from
        return from * PER_RECORD + sameAt
    }
}
