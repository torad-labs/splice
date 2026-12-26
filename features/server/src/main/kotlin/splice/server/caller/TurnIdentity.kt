package splice.server.caller

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import splice.server.profile.ServerKey
/** Verified credential and effective owner remain different values; the credential is never copied or rewritten. */
internal sealed class TurnPrincipal {
    abstract val actor: ServerKey
    abstract val person: String
    abstract val usageDevice: String

    class Ordinary(override val actor: ServerKey) : TurnPrincipal() {
        init {
            require(actor.ordinary)
        }

        override val person: String get() = actor.person
        override val usageDevice: String get() = actor.prefix
    }

    class Delegated(override val actor: ServerKey, override val person: String) : TurnPrincipal() {
        init {
            require(actor.service?.allows(person) == true)
        }

        // Usage exports and per-device reports must not reveal which service key made the request.
        override val usageDevice: String get() = "delegated"
    }
}

internal object TurnIdentity {
    private val authorized = AttributeKey<TurnPrincipal.Delegated>("splice.server.delegated-turn")

    fun attach(call: ApplicationCall, principal: TurnPrincipal.Delegated) {
        call.attributes.put(authorized, principal)
    }

    fun of(call: ApplicationCall, key: ServerKey): TurnPrincipal {
        val delegated = call.attributes.getOrNull(authorized) ?: return TurnPrincipal.Ordinary(key)
        check(delegated.actor.hash == key.hash)
        return delegated
    }
}

internal fun interface DelegatedKeys {
    operator fun invoke(presented: String?, targets: List<String>): DelegationVerdict
}

internal sealed class DelegationVerdict {
    data class Granted(val principal: TurnPrincipal.Delegated) : DelegationVerdict()

    data class Refused(val denial: DelegationDenial) : DelegationVerdict()
}

internal enum class DelegationDenial {
    NoKey,
    NotService,
    InvalidTarget,
    UnavailableTarget,
}

internal const val ON_BEHALF_OF_HEADER: String = "x-splice-on-behalf-of"
