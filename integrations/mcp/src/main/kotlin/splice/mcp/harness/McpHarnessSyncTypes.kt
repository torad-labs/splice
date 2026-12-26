// Outcome types and injectable seams for multi-harness MCP synchronization.
package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.HUB_FRONT_CONNECT_MS
import splice.core.mcp.McpBearer
import splice.core.mcp.McpHarness
import splice.core.util.HandledFailures
import splice.topology.TopologySnapshot
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path

/** Outcome of syncing one harness to Splice MCP. */
public data class HarnessSyncOutcome(
    public val harness: McpHarness,
    public val ok: Boolean,
    public val changed: Boolean,
    public val serverCount: Int,
    public val hostedCount: Int,
    public val detail: String,
    public val unmanagedCollisions: List<String> = emptyList(),
)

/** Summary of a multi-harness sync pass. */
public data class McpSyncReport(
    public val serverCount: Int,
    public val hostedCount: Int,
    public val endpointPrefix: String,
    public val outcomes: List<HarnessSyncOutcome>,
    public val registrySaveError: String? = null,
) {
    public val allOk: Boolean get() = outcomes.all { it.ok } && registrySaveError == null
}

/** Checks whether the MCP hub front state exists under [stateDir] and its loopback [port] answers. */
public fun interface McpFrontCheck {
    public fun live(stateDir: Path, port: Int): Boolean
}

/** Outcome of a Codex `app-server` RPC sync attempt. */
public sealed class CodexRpcSyncResult(public val error: String?) {
    public data class Synced(public val changed: Boolean = false) : CodexRpcSyncResult(null)

    /** No app-server connection was established. Only this case permits the direct file writer. */
    public object Offline : CodexRpcSyncResult("Codex app-server config API is unavailable.")

    public class Failed(public val reason: String) : CodexRpcSyncResult(reason)
}

/** Strategy for updating Codex via `codex app-server` RPC. */
public fun interface CodexRpcSync {
    public suspend operator fun invoke(codexHome: Path, entries: Map<String, JsonObject>): CodexRpcSyncResult
}

/** Injectable runtime seams for [McpHarnessSync], keeping constructor arity compact and tests hermetic. */
public data class McpHarnessSyncSeams(
    public val osName: String = System.getProperty("os.name").orEmpty(),
    public val frontLive: McpFrontCheck = McpFrontCheck { stateDir, port ->
        val frontState = stateDir.resolve("mcp-hub").resolve("front.json")
        if (!Files.isRegularFile(frontState)) {
            false
        } else {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), HUB_FRONT_CONNECT_MS) }
                true
            } catch (failure: IOException) {
                HandledFailures.record("mcp_harness_sync.probe_front", failure)
                false
            }
        }
    },
    public val codexRpc: CodexRpcSync? = null,
    public val bearerOverride: McpBearer? = null,
    public val controlPortOverride: Int? = null,
    public val snapshot: TopologySnapshot? = null,
)
