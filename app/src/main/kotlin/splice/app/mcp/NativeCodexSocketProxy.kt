package splice.app.mcp

import kotlinx.serialization.json.JsonObject
import splice.client.mcp.TEMPLE_MCP_PROVENANCE_KEY
import splice.client.mcp.TEMPLE_MCP_REGISTERED_SERVICE
import splice.client.mcp.TempleMcpEntry
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Uses an owned Bun WebSocket transport to reach the existing native daemon. Its control socket is WebSocket;
 *  forwarding stdio lines directly to it leaves initialize unanswered. The owned bridge never starts a daemon. */
internal class NativeCodexSocketProxy(private val paths: StatePaths) {
    private val sockets = NativeCodexDaemonSocketDiscovery()
    private val bridgeCommand = NativeCodexBridgeCommand()

    fun present(home: Path): Boolean = socketEndpoint(home) != null

    fun command(home: Path): NativeCodexMcpRpc.LaunchContext? = socketEndpoint(home)?.let { endpoint ->
        TempleMcpEntry(UserHome.dir(), paths = paths).registration().let { registration ->
            registration.takeIf(::registered)?.get("server")?.let { it as? JsonObject }?.let { server ->
                bridge(server, endpoint)
            }
        }
    }

    private fun registered(registration: JsonObject): Boolean =
        JsonScalars.str(registration, TEMPLE_MCP_PROVENANCE_KEY) == TEMPLE_MCP_REGISTERED_SERVICE

    private fun bridge(
        server: JsonObject,
        endpoint: NativeCodexSocketEndpoint,
    ): NativeCodexMcpRpc.LaunchContext? = try {
        bridgeCommand.create(server, installBridge(), endpoint)
    } catch (failure: IOException) {
        HandledFailures.record("native_codex_socket_proxy.install_io", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("native_codex_socket_proxy.install_security", failure)
        null
    }

    /** Linux binds the bridge to this home's daemon generation. Non-Linux retains only a vetted legacy socket. */
    private fun socketEndpoint(home: Path): NativeCodexSocketEndpoint? =
        sockets.find(home) ?: sockets.legacy(legacyControl(home))

    private fun legacyControl(home: Path): Path =
        home.resolve("app-server-control").resolve("app-server-control.sock")

    private fun installBridge(): Path {
        val resource = javaClass.classLoader.getResourceAsStream("splice/mcp/codex-socket-proxy.js")
            ?: throw IOException("the native Codex socket transport is missing from this Splice build")
        val bytes = resource.use { it.readBytes() }
        val file = paths.stateDir.resolve("mcp-services").resolve("codex-socket-proxy.js")
        Files.createDirectories(file.parent)
        SecureFile.writeAtomic0600(file, bytes.decodeToString())
        return file
    }
}
