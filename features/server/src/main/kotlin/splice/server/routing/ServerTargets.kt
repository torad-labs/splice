package splice.server.routing

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.topology.DOOR_SEGMENT
import splice.core.topology.ServerConfig
import splice.server.profile.ServerParts
import splice.server.relay.ChatEndpoint
import splice.server.relay.ProviderCommand
import splice.share.server.SharedHead
/** A keyed command path after aliases have been expanded, before any dialect handles it. */
internal sealed class ServerTarget {
    data object Door : ServerTarget()
    data class Legacy(val head: SharedHead) : ServerTarget()
    data class Direct(val command: ProviderCommand, val endpoint: ChatEndpoint) : ServerTarget()
    data class Missing(val offers: String) : ServerTarget()
}

internal class ServerTargets(
    server: ServerConfig,
    private val parts: ServerParts,
    private val io: CoroutineDispatcher,
) {
    private val allowed = server.commands.toSet()

    suspend fun resolve(name: String): ServerTarget {
        if (name == DOOR_SEGMENT) return ServerTarget.Door
        val provider = if (name in allowed) parts.upstreams.providerChat(name) else null
        if (provider != null) return ServerTarget.Direct(ProviderCommand(name, provider.callableAs), provider.endpoint)
        val heads = withContext(io) { parts.heads.offered() }
        val head = heads.firstOrNull { it.command == name } ?: heads.firstOrNull { it.key == name }
        return head?.let { ServerTarget.Legacy(it) } ?: missing(heads)
    }

    private fun missing(heads: List<SharedHead>): ServerTarget.Missing {
        val offers = heads.map { it.command }.ifEmpty { allowed.toList() }.joinToString(", ").ifEmpty { "nothing" }
        return ServerTarget.Missing(offers)
    }
}
