package splice.codemode.bridge

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.GatewayCustomCall

/** Native wire items several suites send as they are. */
internal object CodeModeNativeFixtures {
    /** A reasoning item and the tool search GPT made after it, in their wire order. */
    val search: List<JsonElement> = listOf(
        """{"type":"reasoning","id":"synthetic-reason","encrypted_content":"synthetic encrypted bytes"}""",
        """{"type":"tool_search_call","call_id":"synthetic-search","arguments":"{}"}""",
        """{"type":"tool_search_output","call_id":"synthetic-search","tools":[{"name":"Unused"}]}""",
    ).map(CodeModeWireItems::item)

    /** GPT's wait [id] on [cell], naming the cell alone: it says nothing about terminating it. */
    fun waitCall(id: String, cell: String): GatewayCustomCall {
        val arguments = """{"cell_id":"$cell"}"""
        return GatewayCustomCall(
            id,
            "wait",
            arguments,
            buildJsonObject {
                put("type", "function_call")
                put("call_id", id)
                put("name", "wait")
                put("arguments", arguments)
            },
        )
    }
}
