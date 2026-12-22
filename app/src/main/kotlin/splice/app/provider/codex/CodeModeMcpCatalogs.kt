package splice.app.provider.codex

import splice.codemode.bridge.catalog.CodeModeMcpSearchCatalog
import splice.control.mcp.catalog.McpSearchCatalogs

/** A head can start before the control server adopts its shared MCP host. */
internal fun interface CodeModeMcpCatalogs {
    fun current(): McpSearchCatalogs?

    fun forHead(headKey: String): CodeModeMcpSearchCatalog = CodeModeSharedMcpSearch {
        current()?.searchCatalogs(headKey).orEmpty()
    }
}
