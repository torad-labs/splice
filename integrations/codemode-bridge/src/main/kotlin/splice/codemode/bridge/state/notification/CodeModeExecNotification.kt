package splice.codemode.bridge.state.notification

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.state.CodeModeWeight
import splice.dialect.responses.request.AssistantPhase
import splice.dialect.responses.request.ResponsesAssistantText

/** What a script's notification adds to its exec record: the text the client was shown and the output GPT reads. */
internal class CodeModeExecNotification(callId: String, text: String) {
    private val receipt = ResponsesAssistantText.item(text, AssistantPhase.COMMENTARY)
    private val output = buildJsonObject {
        put("type", "custom_tool_call_output")
        put("call_id", callId)
        put("name", "exec")
        put("output", text)
    }

    /** What [append] adds to the record, at stored width. */
    val bytes: Long = CodeModeWeight.STORED.json(receipt) + CodeModeWeight.STORED.json(output)

    /** Under the record's key. */
    fun append(record: CodeModeRecord) = record.update {
        copy(
            deliveredOnly = deliveredOnly + receipt,
            progress = progress.copy(nativeNotifications = progress.nativeNotifications + output),
        )
    }
}
