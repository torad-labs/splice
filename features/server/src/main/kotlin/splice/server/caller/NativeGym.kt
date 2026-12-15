package splice.server.caller

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import splice.core.turn.GymRequestObservation
import splice.server.HeadCommand
import splice.server.KeyVerdict
import splice.server.OpenAiRoute
import splice.server.ServedCommand
import splice.server.ServerKey
import splice.server.ServerParts
import splice.server.routing.ServerTarget
import splice.server.routing.ServerTargets
import java.time.Clock

/** The public, non-secret key identifier is its unique prefix, never the key or its hash. */
public data class GymPrincipal(val keyId: String, val person: String, val command: String)

/** Management preflight returns public binding fields or a fixed reason, never the credential. */
public sealed class NativeKeyVerdict {
    public data class Eligible(val keyId: String, val person: String, val command: String) : NativeKeyVerdict()

    public data class Refused(val reason: String) : NativeKeyVerdict()
}

public fun interface NativeGymAdmission {
    public fun admit(call: ApplicationCall, principal: GymPrincipal): GymRequestObservation?
}

/** Scoped to one live server listener. The management plane verifies against the same keys and targets as inference. */
public class NativeGym internal constructor(
    private val parts: ServerParts,
    private val targets: ServerTargets,
    private val addresses: ClientAddresses,
    private val adminAccess: AdminAccess,
    private val clock: Clock,
) {
    @Volatile
    internal var admission: NativeGymAdmission? = null

    /** Check a candidate without recording use or retiring older sign-in keys on its device. */
    public suspend fun verifyKey(secret: String, command: String): NativeKeyVerdict {
        val key = verified(secret)
        return when {
            key == null || key.refusalAt(clock.millis()) != null -> NativeKeyVerdict.Refused("invalid_or_inactive_key")
            !key.ordinary -> NativeKeyVerdict.Refused("non_ordinary_key")
            adminAccess.names(key.person) -> NativeKeyVerdict.Refused("admin_key_forbidden")
            !allowed(GymPrincipal(key.prefix, key.person, command)) -> NativeKeyVerdict.Refused("command_unavailable")
            // An imported hash and its public labels are supplied independently. Do not disclose a mislabeled key.
            listOf(key.prefix, key.person, command).any { secret in it } ->
                NativeKeyVerdict.Refused("invalid_or_inactive_key")
            else -> NativeKeyVerdict.Eligible(key.prefix, key.person, command)
        }
    }

    private fun verified(secret: String): ServerKey? = when (val verdict = parts.keys.verify(secret)) {
        is KeyVerdict.Admitted -> verdict.key
        KeyVerdict.Unknown -> parts.keys.nonOrdinary(secret)
        is KeyVerdict.Revoked, is KeyVerdict.Expired -> null
    }

    public suspend fun allowed(binding: GymPrincipal): Boolean {
        if (!recognized(binding)) return false
        val command = chatCommand(binding.command) ?: return false
        return command.name == binding.command && parts.limits.access.refusal(binding.person, command) == null
    }

    private fun recognized(binding: GymPrincipal): Boolean {
        val key = parts.keys.list(binding.person).singleOrNull { it.prefix == binding.keyId } ?: return false
        return eligible(key)
    }

    private fun eligible(key: ServerKey): Boolean =
        key.ordinary &&
            !adminAccess.names(key.person) &&
            key.refusalAt(clock.millis()) == null

    private suspend fun chatCommand(name: String): ServedCommand? = when (val target = targets.resolve(name)) {
        is ServerTarget.Direct -> target.command
        is ServerTarget.Legacy -> parts.upstreams.legacyChat(target.head)?.let { HeadCommand(target.head) }
        ServerTarget.Door, is ServerTarget.Missing -> null
    }

    internal fun begin(call: ApplicationCall, asked: OpenAiRoute.Asked): GymRequestObservation? {
        val port = admission ?: return null
        if (asked.delegated || !eligible(asked.key)) return null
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
