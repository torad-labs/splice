package splice.mcp.harness

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.mcp.RegisteredMcpService
import splice.core.config.UserHome
import splice.core.mcp.McpPlan
import splice.core.util.JsonScalars
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path

/** Batch by native home. Only the sharing plan's MCP-scoped headers belong in a hosted client entry. */
internal class McpServiceClients(private val home: Path) {
    public fun entries(
        services: List<RegisteredMcpService>,
        plan: McpPlan,
        frontPort: Int?,
    ): Map<Path, Map<String, JsonObject>> {
        val clients = linkedMapOf<Path, MutableMap<String, JsonObject>>()
        services.forEach { service ->
            val target = nativeHome(service.codexHome) ?: return@forEach
            val name = service.server.name
            clients.getOrPut(target) { linkedMapOf() }[name] = nativeEntry(name, plan, frontPort)
        }
        return clients
    }

    private fun nativeEntry(name: String, plan: McpPlan, frontPort: Int?): JsonObject {
        val rewritten = plan.rewritten.getValue(name) as JsonObject
        if (name !in plan.hosted) return JsonObject(rewritten - "type")
        return buildJsonObject {
            val url = frontPort?.let { "http://127.0.0.1:$it/mcp/$name" } ?: JsonScalars.str(rewritten, "url")
            put("url", checkNotNull(url))
            rewritten["headers"]?.let { put("http_headers", it) }
        }
    }

    internal fun nativeHome(declared: String?): Path? {
        val target = declared?.takeIf(String::isNotBlank)?.let(PathProbe::spelled)
            ?: UserHome.codexDefault(home).takeIf { Files.isDirectory(it) }
        return target?.toAbsolutePath()?.normalize()
    }
}
