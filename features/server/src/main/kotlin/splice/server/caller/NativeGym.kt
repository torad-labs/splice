package splice.server.caller

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import splice.core.turn.GymRequestObservation
import splice.server.HeadCommand
import splice.server.OpenAiRoute
import splice.server.ServedCommand
import splice.server.ServerParts
import splice.server.routing.ServerTarget
import splice.server.routing.ServerTargets
import java.time.Clock

/** The public, non-secret key identifier is its unique prefix, never the key or its hash. */
public data class GymPrincipal(val keyId: String, val person: String, val command: String)

public fun interface NativeGymAdmission {
    public fun admit(call: ApplicationCall, principal: GymPrincipal): GymRequestObservation?
}

/** Scoped to one live server listener. The management plane verifies against the same keys and targets as inference. */
public class NativeGym internal constructor(
    private val parts: ServerParts,
    private val targets: ServerTargets,
    private val addresses: ClientAddresses,
    private val clock: Clock,
) {
    @Volatile
    internal var admission: NativeGymAdmission? = null

    public suspend fun allowed(binding: GymPrincipal): Boolean {
        if (!recognized(binding)) return false
        val command = chatCommand(binding.command) ?: return false
        return command.name == binding.command && parts.limits.access.refusal(binding.person, command) == null
    }

    private fun recognized(binding: GymPrincipal): Boolean {
        val key = parts.keys.list(binding.person).singleOrNull { it.prefix == binding.keyId } ?: return false
        return key.ordinary && key.refusalAt(clock.millis()) == null
    }

    private suspend fun chatCommand(name: String): ServedCommand? = when (val target = targets.resolve(name)) {
        is ServerTarget.Direct -> target.command
        is ServerTarget.Legacy -> parts.upstreams.legacyChat(target.head)?.let { HeadCommand(target.head) }
        ServerTarget.Door, is ServerTarget.Missing -> null
    }

    internal fun begin(call: ApplicationCall, asked: OpenAiRoute.Asked): GymRequestObservation? {
        val port = admission ?: return null
        if (asked.delegated || !asked.key.ordinary) return null
        return if (local(call)) {
            port.admit(call, GymPrincipal(asked.key.prefix, asked.key.person, asked.command.name))
        } else {
            null
        }
    }

    private fun local(call: ApplicationCall): Boolean {
        val peer = call.request.local.remoteAddress
        val headers = call.request.headers
        if (headers.contains(HttpHeaders.XForwardedFor) || headers.contains("Forwarded")) return false
        return addresses.verified(peer, null) == peer && peer in loopback
    }

    private val loopback = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1")
}
