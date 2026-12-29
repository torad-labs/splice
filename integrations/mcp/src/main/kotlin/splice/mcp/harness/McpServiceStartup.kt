package splice.mcp.harness

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.mcp.McpServiceRegistry
import splice.control.mcp.McpHost
import splice.control.mcp.McpReply
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessDispatchers

/** Boot and live refresh use the same installation snapshot and sharing decision for each service. */
public class McpServiceStartup(
    private val paths: StatePaths,
    private val log: LogSink,
    private val native: CodexRpcSync = CodexRpcSync { home, entries ->
        NativeCodexMcp(paths, log).installAllWithStatus(home, entries)
    },
) {
    public suspend fun refresh(host: McpHost, frontPort: Int?): McpReply {
        val services = McpServiceRegistry(paths.homeDir, paths.envReader, paths).read()
        if (services.isEmpty()) return reply(null, registered = false)
        val plan = host.sharing.plan(services.map { it.input() })
        val front = withContext(ProcessDispatchers().io()) {
            frontPort?.takeIf { McpFrontSocket().answers(it, "mcp_service_startup") }
        }
        val failures = plan.hosted.keys.mapNotNull { start(host, it, front) }
        val clients = McpServiceClients(paths.homeDir).entries(services, plan, front)
        val nativeFailures = clients.mapNotNull { (target, entries) ->
            native(target, entries).error
        }
        val errors = failures + nativeFailures
        errors.forEach { log("[mcp-service] ${LogSafe.str(it)}\n") }
        return reply(errors.firstOrNull(), registered = true)
    }

    private suspend fun start(host: McpHost, name: String, frontPort: Int?): String? {
        val label = "$name MCP"
        return if (frontPort != null) {
            val started = host.hub?.start(buildJsonObject { put("server", name) }.toString())
            if (started?.status == HttpStatus.OK) null else "$label could not start through Splice's hub."
        } else {
            val started = host.probe.test(name)
            if (started.ok) null else "$label could not start through Splice's host (${started.kind})."
        }
    }

    private fun reply(error: String?, registered: Boolean): McpReply = McpReply(
        if (error == null) HttpStatus.OK else HttpStatus.SERVICE_UNAVAILABLE,
        buildJsonObject {
            put("ok", error == null)
            put("registered", registered)
            error?.let { put("error", it) }
        }.toString(),
    )
}
