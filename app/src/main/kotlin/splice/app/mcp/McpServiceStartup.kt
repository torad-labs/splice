package splice.app.mcp

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.mcp.HUB_FRONT_CONNECT_MS
import splice.client.mcp.McpServiceCompatibility
import splice.client.mcp.McpServiceRegistry
import splice.control.mcp.McpHost
import splice.control.mcp.McpReply
import splice.core.config.StateDirOrigin
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path

/** Boot and live refresh use the same installation snapshot and sharing decision for each service. */
internal class McpServiceStartup(
    private val paths: StatePaths,
    private val log: LogSink,
    private val native: CodexRpcSync = CodexRpcSync { home, entries ->
        NativeCodexMcp(paths, log).installAllWithStatus(home, entries)
    },
) {
    suspend fun refresh(host: McpHost, home: Path, frontPort: Int?): McpReply {
        val services = McpServiceRegistry(home, paths.envReader, paths).read()
        if (services.isEmpty()) return reply(null, registered = false)
        val plan = host.sharing.plan(services.map { it.input() })
        val front = withContext(ProcessDispatchers().io()) { frontPort?.takeIf(::frontAnswers) }
        val failures = plan.hosted.keys.mapNotNull { start(host, it, front) }
        val user = if (paths.origin == StateDirOrigin.OVERRIDE) home else UserHome.dir(paths.envReader)
        val clients = McpServiceClients(user).entries(services, plan, front)
        val nativeFailures = clients.mapNotNull { (target, entries) ->
            val result = native(target, entries)
            if (result.ok) null else result.error ?: "Native Codex MCP config could not be refreshed."
        }
        val errors = failures + nativeFailures
        errors.forEach { log("[mcp-service] $it\n") }
        return reply(errors.firstOrNull(), registered = true)
    }

    private suspend fun start(host: McpHost, name: String, frontPort: Int?): String? {
        val label = "${McpServiceCompatibility.displayName(name)} MCP"
        return if (frontPort != null) {
            val started = host.hub?.start(buildJsonObject { put("server", name) }.toString())
            if (started?.status == HttpStatus.OK) null else "$label could not start through Splice's hub."
        } else {
            val started = host.probe.test(name)
            if (started.ok) null else "$label could not start through Splice's host (${started.kind})."
        }
    }

    /** Installed binaries alone do not mean the separately socket-activated front is listening. */
    private fun frontAnswers(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), HUB_FRONT_CONNECT_MS) }
        true
    } catch (failure: IOException) {
        HandledFailures.record("mcp_service_startup.probe_front", failure)
        false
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
