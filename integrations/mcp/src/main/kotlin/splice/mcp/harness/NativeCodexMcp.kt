package splice.mcp.harness

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.storage.config.StatePaths
import java.nio.file.Path

// why: bounds proxy mode before installation falls back to an owned stdio connection.
private const val NATIVE_CODEX_PROXY_TIMEOUT_MS = 1_000L

// why: bounds the owned stdio config connection when the shared proxy path is unavailable.
private const val NATIVE_CODEX_DIALOG_TIMEOUT_MS = 15_000L
private const val NATIVE_CODEX_UNAVAILABLE_REASON = "Codex app-server config API is unavailable."

public class NativeCodexMcp(
    paths: StatePaths,
    private val log: LogSink,
) {
    private val config = NativeCodexMcpConfig(paths)
    private val rpc = NativeCodexMcpRpc(log)

    public suspend fun installAllWithStatus(home: Path, entries: Map<String, JsonObject>): CodexRpcSyncResult {
        if (entries.isEmpty()) return CodexRpcSyncResult(ok = true, changed = false)
        val configFile = home.resolve("config.toml").toAbsolutePath().normalize()
        val session = connect(home) ?: return CodexRpcSyncResult(ok = false, error = NATIVE_CODEX_UNAVAILABLE_REASON)
        return try {
            val changed = config.installAll(session, configFile, entries)
            val status = if (changed) "updated" else "matched"
            log("[mcp-service] Native Codex MCP config ${LogSafe.str(status)}.\n")
            CodexRpcSyncResult(ok = true, changed = changed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeCodexMcpConfigFailure) {
            log(failure.reason)
            CodexRpcSyncResult(ok = false, error = failure.reason)
        } catch (failure: NativeCodexMcpRpcFailure) {
            log(failure.reason)
            CodexRpcSyncResult(ok = false, error = failure.reason)
        } finally {
            session.close()
        }
    }

    private suspend fun connect(home: Path): NativeCodexMcpRpcSession? {
        val proxy = rpc.connect(
            home,
            NativeCodexMcpRpc.LaunchContext(listOf("codex", "app-server", "proxy")),
            NATIVE_CODEX_PROXY_TIMEOUT_MS,
        )
        if (proxy != null) return proxy
        log("[mcp-service] Native Codex app-server proxy unavailable; using an owned stdio config connection.\n")
        return rpc.connect(
            home,
            NativeCodexMcpRpc.LaunchContext(listOf("codex", "app-server", "--stdio")),
            NATIVE_CODEX_DIALOG_TIMEOUT_MS,
        )
    }
}
