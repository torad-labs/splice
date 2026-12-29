package splice.codemode.bridge.state.replay

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CODE_MODE_FIELD_ROLE
import splice.codemode.bridge.CODE_MODE_FIELD_TYPE
import splice.codemode.bridge.CODE_MODE_ROLE_USER
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodexCodeModeHistoryCodec
import splice.codemode.bridge.history.CodeModeDeliveredEchoes
import splice.codemode.bridge.history.CodeModeOwnership
import splice.codemode.bridge.history.CodeModeScriptPlacements
import splice.core.client.ClientNotes
import splice.core.util.JsonScalars
import splice.dialect.responses.request.AssistantPhase
import splice.dialect.responses.request.ResponsesAssistantText
import splice.dialect.responses.request.ResponsesContextMessage

/** Locates delivered prose without consuming callbacks, context or unrelated client content. */
internal class CodeModeClientEchoes(
    private val codec: CodexCodeModeHistoryCodec,
    private val ownership: CodeModeOwnership,
    scripts: CodeModeScriptPlacements,
) {
    private val delivered = CodeModeDeliveredEchoes(codec, scripts)
    private val notes = ClientNotes()

    fun indexes(
        items: List<JsonElement>,
        boundary: Int,
        record: CodeModeRecord,
        candidateMedia: Map<String, List<JsonElement>> = emptyMap(),
    ): Set<Int> {
        val tailEcho = delivered.indexes(items, record, boundary)
        if (tailEcho.isNotEmpty()) return tailEcho
        if (record.carry.continuity.isNotEmpty() && codec.continuityAt(items, boundary, record.carry.continuity)) {
            return (boundary until boundary + record.carry.continuity.size).toSet()
        }
        val expected = record.issued.mapNotNull { step ->
            step.deliveredText?.takeUnless(String::isEmpty)?.let {
                ResponsesAssistantText.item(it, AssistantPhase.COMMENTARY)
            }
        }
        return if (expected.isEmpty()) emptySet() else echoedIndexes(items, boundary, record, expected, candidateMedia)
    }

    fun skippable(
        item: JsonElement,
        index: Int,
        record: CodeModeRecord,
        owned: Set<String>,
        followUps: Set<Int>,
    ): Boolean {
        val callback = ownership.isCallback(item, owned) || ownership.isOpaque(item, record.origin.outerCallId)
        return callback || index in followUps || isSystemMessage(item)
    }

    fun isInterruption(element: JsonElement): Boolean {
        val item = element as? JsonObject ?: return false
        return codec.string(item, CODE_MODE_FIELD_ROLE) == CODE_MODE_ROLE_USER &&
            notes.isInterruption(codec.string(item, "content"))
    }

    /** Text for the model that the client wrote itself, some of it in the person's place. */
    fun isSystemMessage(element: JsonElement): Boolean {
        val item = element as? JsonObject
        val message = codec.string(item, CODE_MODE_FIELD_TYPE) in setOf("", "message")
        return ResponsesContextMessage.isContext(item) || message && when (codec.string(item, CODE_MODE_FIELD_ROLE)) {
            ResponsesContextMessage.CLIENT_ROLE -> true
            "assistant" -> codec.string(item, "content") == "No response requested."
            CODE_MODE_ROLE_USER -> JsonScalars.str(item, "content")?.let(notes::only) == true
            else -> false
        }
    }

    private fun echoedIndexes(
        items: List<JsonElement>,
        boundary: Int,
        record: CodeModeRecord,
        expected: List<JsonElement>,
        candidateMedia: Map<String, List<JsonElement>>,
    ): Set<Int> {
        val followUps = ownership.followUps(items, record, candidateMedia)
        val owned = record.clientIds()
        val matched = linkedSetOf<Int>()
        for (at in boundary until items.size) {
            if (codec.continuityAt(items, at, listOf(expected[matched.size]))) {
                matched += at
                if (matched.size == expected.size) return matched
            } else if (!skippable(items[at], at, record, owned, followUps)) {
                return emptySet()
            }
        }
        return emptySet()
    }
}
