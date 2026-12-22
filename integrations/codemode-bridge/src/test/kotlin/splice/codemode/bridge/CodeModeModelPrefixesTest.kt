package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.bridge.catalog.CodeModePresentation

/** A model's own tool guidance, as the exec tool it is sent describes the turn's tools. */
class CodeModeModelPrefixesTest : CodeModeBridgeTestSupport() {
    private val builtin = """{"builtin_tool_namespaces":{"functions":"Own guidance."}}"""

    @Test
    fun `guidance for built-in tools reaches a turn that has one of Claude's own tools`() {
        val manual = manual(setOf("Read", "mcp__docs__find"), """{"indirect_description_prefixes":$builtin}""")
        assertTrue(manual.contains("## functions\nOwn guidance.\n\n### "), manual)
    }

    @Test
    fun `a deferred built-in tool counts and a turn of only MCP tools does not`() {
        val tools = """{"indirect_description_prefixes":$builtin}"""
        assertTrue(manual(setOf("mcp__docs__find", "Later"), tools).contains("Own guidance."))
        assertFalse(manual(setOf("mcp__docs__find"), tools).contains("Own guidance."))
    }

    @Test
    fun `a catalog over its prefix budget is refused with the message Codex gives`() {
        val table = """"functions_namespace_functions_description_prefixes":{"Absent":"${"x".repeat(513)}"}"""
        val refused = assertThrows(IllegalArgumentException::class.java) { manual(setOf("Read"), "{$table}") }
        assertEquals(
            "Model catalog tool description prefixes total 513 UTF-8 bytes, " +
                "exceeding description_prefix_budget_bytes (512)",
            refused.message,
        )
        assertTrue(manual(setOf("Read"), """{$table,"description_prefix_budget_bytes":513}""").contains("### `Read`"))
    }

    private fun manual(tools: Set<String>, messages: String): String {
        val model = Json.parseToJsonElement("""{"tools":$messages}""").jsonObject
        val declared = tools.filter { it != "Later" }.joinToString(",") {
            """{"type":"function","name":"$it","description":"Tool $it.","parameters":{"type":"object"}}"""
        }
        val request: JsonObject = Json.parseToJsonElement(
            """{"input":[{"type":"additional_tools","role":"developer","tools":[$declared]},
            {"role":"user","content":"start"}]}""",
        ).jsonObject
        val policy = CodeModeToolPolicy(presentation = CodeModePresentation(modelMessages = model))
        val surface = bridge(ScriptedRuntime(ArrayDeque())).injectTool(request, tools, policy)
        val group = surface.getValue("input").jsonArray[0].jsonObject.getValue("tools").jsonArray[0].jsonObject
        return group.getValue("tools").jsonArray[0].jsonObject.getValue("description").jsonPrimitive.content
    }
}
