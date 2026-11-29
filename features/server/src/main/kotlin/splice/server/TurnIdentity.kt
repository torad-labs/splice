package splice.server

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import splice.core.wire.HttpStatus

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

    class Refused(denial: DelegationDenial) : DelegationVerdict() {
        val status: Int = denial.status
        val why: String = denial.why
    }
}

internal enum class DelegationDenial(val status: Int, val why: String) {
    NoKey(HttpStatus.UNAUTHORIZED, "a live server key is required"),
    NotService(HttpStatus.FORBIDDEN, "delegation requires an operator-issued service key"),
    InvalidTarget(HttpStatus.BAD_REQUEST, "send one canonical owner ID in X-Splice-On-Behalf-Of"),
    UnavailableTarget(HttpStatus.FORBIDDEN, "the service cannot act for this owner"),
}

internal const val ON_BEHALF_OF_HEADER: String = "X-Splice-On-Behalf-Of"
