// Desktop can refresh a note alongside old user text as it sends the next message.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

internal data class DoorNote(val anchor: String, val original: String, val text: String) {
    fun matches(old: DoorNote?, heard: String): Boolean = old?.original == heard && old.anchor == anchor
}

/** Keep annotations separate only for comparing an already delivered prefix of a named chat. Never strip text.
 * A standalone report, pasted markup, tool result or interruption is a message in its own right. */
internal object DoorNotes {
    private val digests = DoorDigests()

    fun of(messages: List<JsonObject>): Map<Int, DoorNote> = buildMap {
        messages.forEachIndexed { index, row ->
            if (JsonScalars.str(row, ASK_ROLE) != ASK_USER) return@forEachIndexed
            val blocks = row[ASK_CONTENT] as? JsonArray ?: return@forEachIndexed
            val leading = blocks.takeWhile { element ->
                val block = element as? JsonObject
                val text = JsonScalars.str(block, ASK_TEXT)?.trim().orEmpty()
                JsonScalars.str(block, ASK_TYPE) == ASK_TEXT && text.startsWith("<system-reminder>") &&
                    text.endsWith("</system-reminder>") && "</system-reminder>" !in text.dropLast(CLOSE.length)
            }
            if (leading.isEmpty()) return@forEachIndexed
            val rest = blocks.drop(leading.size)
            if (rest.isEmpty() || !rest.all { element ->
                    val block = element as? JsonObject
                    JsonScalars.str(block, ASK_TYPE) == ASK_TEXT && !JsonScalars.str(block, ASK_TEXT).isNullOrBlank()
                }
            ) return@forEachIndexed
            val anchor = digests.message(JsonObject(row + (ASK_CONTENT to JsonArray(rest))))
            val value = leading.joinToString("\n") { JsonScalars.str(it as JsonObject, ASK_TEXT).orEmpty() }
            // The digest list starts with the system prompt.
            put(index + 1, DoorNote(anchor, digests.message(row), value))
        }
    }

    fun revisions(transcript: DoorAgyTranscript, previous: Map<Int, DoorNote>): String? =
        transcript.notes.mapNotNull { (at, note) ->
            if (at == transcript.said.lastIndex || previous[at]?.anchor != note.anchor ||
                previous[at]?.text == note.text
            ) {
                null
            } else {
                "Updated background on earlier user message $at:\n${note.text}"
            }
        }.joinToString("\n\n").ifEmpty { null }

    private const val CLOSE = "</system-reminder>"
}
