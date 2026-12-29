package splice.control.mcp

import kotlinx.serialization.json.JsonObject
import splice.core.mcp.McpServerSpec
import splice.core.mcp.McpSharing
import splice.core.util.LogSafe
import splice.core.util.LogSink

internal fun interface HostedServerNames {
    fun deliver(names: List<String>)
}

internal fun interface HostedServerNotificationPublication {
    fun publish(server: HostedServer, child: Process, notification: HostedServerNames)
}

/** Routes a child's notifications only while the registry holds that exact published instance. */
internal class HostedServerNotifications(
    private val publication: HostedServerNotificationPublication,
    private val sessions: McpSessions,
    private val codec: JsonRpcCodec,
    private val sharing: McpSharing,
    private val spec: McpServerSpec,
    private val log: LogSink,
) : NotificationSink {
    @Volatile private var owner: HostedServer? = null

    fun bind(server: HostedServer) {
        owner = server
    }

    override fun onNotification(child: Process, msg: JsonObject) {
        publish(child, HostedServerNames { names -> names.forEach { sessions.fanOut(it, codec.encode(msg)) } })
    }

    override fun onProgress(child: Process, sessionId: String, msg: JsonObject) {
        publish(
            child,
            HostedServerNames { names ->
                names.forEach { sessions.deliver(it, sessionId, codec.encode(msg)) }
            },
        )
    }

    override fun onRootsAsked() {
        sharing.rootsAsked(spec)
        log("[mcp-host] ${LogSafe.str(spec.name)}: asks its client for roots, so each later session starts its own\n")
    }

    private fun publish(child: Process, notification: HostedServerNames) {
        owner?.let { publication.publish(it, child, notification) }
    }
}
