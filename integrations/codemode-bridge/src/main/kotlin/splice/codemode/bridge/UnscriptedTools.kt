// The client's tools that no script calls. A script reads what a call answers and nothing else. Claude Code answers a
// Skill call with a line that names the skill, and writes the skill's instructions beside that answer, so a script
// never had them to give to GPT. GPT therefore calls Skill itself, beside exec and wait, as Codex keeps some of its own
// tools out of scripts (ToolExposure::DirectModelOnly, codex-rs/tools/src/tool_executor.rs at rust-v0.179.0).
package splice.codemode.bridge

import splice.codemode.bridge.clientscripts.CLIENT_SCRIPT_TOOL
import splice.core.client.SKILL_TOOL
import splice.core.wire.ToolDefinition
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.upstream.codemode.CodeModeFoundTool

internal class UnscriptedTools {
    // Desktop opens an MCP App from its own tool call. Wrapping the call in a script returns only the
    // server's acknowledgement and loses the UI. Keep the drawing tools direct, including after ToolSearch.
    private val direct = setOf(
        SKILL_TOOL,
        "mcp__visual__show_widget",
        "mcp__visualize__show_widget",
        "mcp__visual__html_render",
        "mcp__tableapp__render_table",
        "mcp__templateapp__show_note",
    )

    // The script tool carries GPT's scripts, and GPT never sees it.
    private val names = direct + CLIENT_SCRIPT_TOOL

    /** Whether GPT calls the tool [name] itself. */
    fun isDirect(name: String?): Boolean = name in direct

    fun without(tools: Set<String>): Set<String> = tools - names

    fun without(tools: ResponsesDynamicToolChanges.Availability): ResponsesDynamicToolChanges.Availability = tools.copy(
        initiallyAvailable = tools.initiallyAvailable.filterNot(::unscripted),
        currentNames = tools.currentNames - names,
        knownDefinitions = tools.knownDefinitions.filterNot(::unscripted),
        currentDefinitions = tools.currentDefinitions.filterNot(::unscripted),
    )

    private fun unscripted(tool: ToolDefinition): Boolean = tool.name in names

    /** What a script whose search found the tool [name] is told, when GPT calls that one itself. */
    fun found(name: String): CodeModeFoundTool? = if (isDirect(name)) {
        CodeModeFoundTool(name, "$name is not for scripts: call functions.$name yourself.", nested = false)
    } else {
        null
    }
}
