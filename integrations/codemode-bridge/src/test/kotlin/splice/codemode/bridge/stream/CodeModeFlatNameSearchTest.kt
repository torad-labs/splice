// Codex's index writes an MCP tool's server and name run together, `mcp__parityecho`, where Claude Code and GPT's manual
// write `mcp__parity__echo`. Codex's search finds only the first. Ours finds the tool by either.
package splice.codemode.bridge.stream

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.codemode.bridge.CodeModeToolPolicy
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.catalog.CodeModeTurnCatalog
import splice.codemode.bridge.stream.native.CodeModeSearchCell
import splice.core.util.JsonScalars
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeManual
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.CodeModeToolSearch
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.search.CodeModeMcpSearchIdentity
import splice.upstream.codemode.search.CodeModeMcpSearchInfo

class CodeModeFlatNameSearchTest {
    @Test
    fun `a search for either spelling of an MCP tool's name finds the tool`() = runTest {
        for (query in listOf("mcp__parityecho", "mcp__parity__echo")) {
            val script = SearchingCell(query)
            CodeModeSearchCell(script, turn()).observe(0)
            assertEquals(listOf("mcp__parity__echo"), script.found(), query)
        }
    }

    private fun turn(): CodexCodeModeBridge.Turn {
        val names = listOf("echo", "structured").associateBy { "mcp__parity__$it" }
        val tools = names.keys + CodeModeToolSearch.FUNCTION_NAME
        return CodexCodeModeBridge.Turn(
            "session",
            "conversation",
            "fixture",
            tools,
            catalog = CodeModeTurnCatalog(
                definitions = tools.map { CodeModeManual.NestedTool(it, "What $it does", null) },
                policy = CodeModeToolPolicy(deferredNames = names.keys),
                mcpSearch = names.mapValues { (declared, name) ->
                    val identity = CodeModeMcpSearchIdentity("mcp__parity$name", name, name, "parity")
                    CodeModeMcpSearchInfo(identity, declarationName = declared)
                },
            ),
        )
    }

    /** A script that makes one ranked search and ends once it has the answer. */
    private class SearchingCell(private val query: String) : NativeCodeModeCell {
        private val given = mutableListOf<CodeModeResult>()
        override val cellId = "fixture"

        fun found(): List<String> {
            val answer = Json.parseToJsonElement(given.single().output).jsonObject
            return answer.getValue("tools").jsonArray.map { JsonScalars.str(it.jsonObject, "name").orEmpty() }
        }

        override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = observe(0)

        override suspend fun submitResults(results: List<CodeModeResult>) {
            given += results
        }

        override suspend fun observe(yieldTimeMs: Long): CodeModeStep = if (given.isEmpty()) {
            val arguments = JsonObject(mapOf("query" to JsonPrimitive(query)))
            CodeModeStep.Calls(listOf(CodeModeCall("find", CodeModeToolSearch.FUNCTION_NAME, arguments)))
        } else {
            CodeModeStep.Completed("")
        }

        override suspend fun terminate(): CodeModeStep = CodeModeStep.Completed("")
        override fun close() = Unit
    }
}
