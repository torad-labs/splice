package splice.core.turn

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

class ToolSurfaceRequestShaperTest {
    private val policy = ToolSurfacePolicy(listOf("Read"), compactToolResults = true, maxToolResultBytes = 40)
    private val shaper = ToolSurfaceRequestShaper

    @Test
    fun `Messages filters name and type and omits auto when the last declaration disappears`() {
        val raw = obj("""{"tools":[{"name":"Read"},{"type":"web_search"}],"tool_choice":{"type":"any"}}""")
        val result = shaped(shaper.shapeAnthropicRequest(raw, policy))
        assertEquals(2, result.declaredToolsCount)
        assertEquals(1, result.filteredToolsCount)
        assertEquals(obj("""{"tools":[{"name":"Read"}],"tool_choice":{"type":"any"}}"""), result.request)
        val auto = obj("""{"tools":[{"type":"web_search"}],"tool_choice":{"type":"auto"}}""")
        assertEquals(obj("{}"), shaped(shaper.shapeAnthropicRequest(auto, policy)).request)
        refused(shaper.shapeAnthropicRequest(raw, policy.copy(allowTools = emptyList())))
        refused(shaper.shapeAnthropicRequest(obj("""{"tool_choice":{"type":"any"}}"""), policy))
        refused(shaper.shapeAnthropicRequest(obj("""{"tool_choice":{"type":"tool","name":"Write"}}"""), policy))
    }

    @Test
    fun `restricted Messages rejects server connectors before stripping declarations`() {
        for (servers in listOf("""[{"name":"remote"}]""", "{}", "false", "42", "\"\"")) {
            val raw = obj("""{"mcp_servers":$servers,"tools":[{"name":"Write"}]}""")
            val result = shaper.shapeAnthropicRequest(raw, policy)
            assertEquals(
                ToolShapeOutcome.Refused("mcp_servers is disallowed under active session tool-surface policy", 1, 1),
                result,
            )
        }
        val toolset = obj("""{"tools":[{"type":"mcp_toolset","mcp_server_name":"remote"}]}""")
        val denyOnly = ToolSurfacePolicy(denyTools = listOf("Write"), stripDisallowedFromRequest = false)
        assertEquals(
            ToolShapeOutcome.Refused("mcp_toolset is disallowed under active session tool-surface policy", 1, 0),
            shaper.shapeAnthropicRequest(toolset, denyOnly),
        )
        refused(shaper.shapeAnthropicRequest(toolset, ToolSurfacePolicyCodec.intersect(ToolSurfacePolicy(), policy)))
    }

    @Test
    fun `unrestricted Messages keeps connectors and restrictions tolerate empty and null server lists`() {
        val raw = obj("""{"mcp_servers":[{"name":"remote"}],"tools":[{"type":"mcp_toolset"}]}""")
        val unrestricted = ToolSurfacePolicy(compactToolResults = true)
        assertEquals(raw, shaped(shaper.shapeAnthropicRequest(raw, unrestricted)).request)
        for (servers in listOf("[]", "null")) {
            val empty = obj("""{"mcp_servers":$servers}""")
            assertEquals(empty, shaped(shaper.shapeAnthropicRequest(empty, policy)).request)
        }
    }

    @Test
    fun `Chat accounts for both declaration formats and refuses disallowed choices even when not stripping`() {
        val input = obj(
            """{"tools":[{"function":{"name":"Read"}},{"name":"Delete"}],
                "functions":[{"name":"Read"},{"name":"Write"}],"tool_choice":"required"}""",
        )
        val result = shaped(shaper.shapeOpenAiChatRequest(input, policy))
        assertEquals(4, result.declaredToolsCount)
        assertEquals(2, result.filteredToolsCount)
        val survivors = """{"tools":[{"function":{"name":"Read"}}],"functions":[{"name":"Read"}],
            "tool_choice":"required"}"""
        assertEquals(obj(survivors), result.request)
        val keep = policy.copy(stripDisallowedFromRequest = false)
        assertEquals(input, shaped(shaper.shapeOpenAiChatRequest(input, keep)).request)
        val denied = keep.copy(allowTools = emptyList())
        refused(shaper.shapeOpenAiChatRequest(input, denied))
        for (choice in listOf(
            """{"tool_choice":{"type":"function","function":{"name":"Write"}}}""",
            """{"tool_choice":{"type":"custom","custom":{"name":"Write"}}}""",
            """{"tool_choice":{"name":"Write"}}""",
            """{"function_call":{"name":"Write"}}""",
            """{"tool_choice":{"type":"custom","function":{"name":"Read"},"custom":{"name":"Write"}}}""",
        )) refused(shaper.shapeOpenAiChatRequest(obj(choice), keep))
        val auto = obj("""{"tools":[{"name":"Write"}],"tool_choice":"auto"}""")
        assertEquals(obj("{}"), shaped(shaper.shapeOpenAiChatRequest(auto, policy)).request)
    }

    @Test
    fun `Chat allowed_tools cannot force a disallowed or empty set`() {
        val raw = """{"tools":[{"function":{"name":"Read"}}],"tool_choice":{"type":"allowed_tools",
            "allowed_tools":{"mode":"required","tools":[{"type":"function","function":{"name":"Read"}}]}}}"""
        assertEquals(obj(raw), shaped(shaper.shapeOpenAiChatRequest(obj(raw), policy)).request)
        val expanded = policy.copy(allowTools = listOf("Read", "Missing"))
        val subset = raw.replaceAfterLast("[", """{"name":"Missing"}]}}}""")
        refused(shaper.shapeOpenAiChatRequest(obj(subset), expanded))
        val mixed = raw.replaceAfterLast("[", """{"name":"Read"},{"name":"Missing"}]}}}""")
        val onlyRead = raw.replaceAfterLast("[", """{"name":"Read"}]}}}""")
        assertEquals(obj(onlyRead), shaped(shaper.shapeOpenAiChatRequest(obj(mixed), expanded)).request)
        refused(shaper.shapeOpenAiChatRequest(obj(raw.replace("Read", "Write")), policy))
        refused(shaper.shapeOpenAiChatRequest(obj(raw.replaceAfterLast("[", "]}}}")), policy))
    }

    @Test
    fun `one result budget spans blocks without touching user text or media in either dialect`() {
        val blocks = """[{"type":"text","text":"ok    a"},{"type":"image","data":"keep"},
            {"type":"text","text":"${"🍎".repeat(32)}"}]"""
        val prompt = """{"role":"user","content":"keep    spaces"}"""
        val chat = obj(
            """{"messages":[$prompt,{"role":"tool","content":$blocks},{"role":"tool","content":"x    y"}]}""",
        )
        val messages = shaped(shaper.shapeOpenAiChatRequest(chat, policy)).request.getValue("messages").jsonArray
        assertEquals(obj(prompt), messages.first())
        assertEquals("x y", JsonScalars.str(messages.last().jsonObject, "content"))
        val result = messages[1].jsonObject.getValue("content").jsonArray
        assertEquals(obj("""{"type":"image","data":"keep"}"""), result[1])
        val text = result.joinToString("") { JsonScalars.strIfString(it.jsonObject["text"]) }
        assertTrue(text.startsWith("ok a"))
        assertTrue("omitted" in text)
        assertTrue(JsonWire.byteSize(text) <= 40)
        val anthropic = obj(
            """{"messages":[{"role":"user","content":[{"type":"tool_result","content":$blocks},
                {"type":"tool_result","content":"x    y"}]}]}""",
        )
        val shaped = shaped(shaper.shapeAnthropicRequest(anthropic, policy)).request
        val content = shaped.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(result, content.first().jsonObject["content"])
        assertEquals("x y", JsonScalars.str(content.last().jsonObject, "content"))
    }

    private fun obj(text: String): JsonObject = checkNotNull(JsonScalars.strictObjectOrNull(Json, text))

    private fun shaped(result: ToolShapeOutcome) = assertInstanceOf(ToolShapeOutcome.Shaped::class.java, result)

    private fun refused(result: ToolShapeOutcome) {
        assertFalse(assertInstanceOf(ToolShapeOutcome.Refused::class.java, result).reason.isBlank())
    }
}
