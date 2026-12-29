package splice.setup.mcp.sync

import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessSyncSeams

/** A Linux machine where neither splice's MCP front nor the Codex app answers. */
internal object OfflineMcp {
    fun seams(): McpHarnessSyncSeams = McpHarnessSyncSeams(
        osName = "Linux",
        frontLive = McpFrontCheck { _, _ -> false },
        codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
        bearerOverride = { "TEST-BEARER" },
    )
}
