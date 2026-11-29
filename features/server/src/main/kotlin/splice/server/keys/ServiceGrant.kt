package splice.server.keys

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import splice.core.topology.identity.ServerOwnerIds

/** An inference-only grant, stored on one key at issuance. No grant is inferred from its owner or its source. */
@Serializable
public class ServiceGrant(@SerialName("allowed_targets") private val targets: Set<String>) {
    init {
        require(targets.size in 1..MAX_TARGETS && targets.all { ServiceTarget.canonical(it) == it }) {
            "a service key needs 1–32 distinct canonical owner IDs"
        }
    }

    internal fun allows(person: String): Boolean = person in targets

    /** The committed grant must not retain the caller's mutable collection. */
    internal fun forStore(): ServiceGrant = ServiceGrant(targets.toSet())

    internal fun describe(to: JsonObjectBuilder) {
        to.put("kind", "service")
        to.put("allowed_targets", buildJsonArray { targets.sorted().forEach { add(JsonPrimitive(it)) } })
    }
}

internal object ServiceTarget {
    fun canonical(value: String): String? {
        if (value.length !in 1..MAX_TARGET_LENGTH || !value.all(::plainHeaderCharacter)) return null
        return ServerOwnerIds.read(value)?.takeIf { it == value }
    }

    private fun plainHeaderCharacter(ch: Char): Boolean = ch in '!'..'~' && ch !in ",/\\"
}

internal sealed class GrantRequest {
    data class Valid(val grant: ServiceGrant? = null) : GrantRequest()
    data object Invalid : GrantRequest()
}

internal object ServiceGrantReader {
    fun read(body: JsonObject?): GrantRequest {
        val kind = body?.get("kind")
        val targets = body?.get("allowed_targets")
        val ordinary = kind == null || kind == JsonPrimitive("ordinary")
        return when {
            ordinary && targets == null -> GrantRequest.Valid()
            kind == JsonPrimitive("service") -> service(targets as? JsonArray)
            else -> GrantRequest.Invalid
        }
    }

    private fun service(values: JsonArray?): GrantRequest {
        if (values == null || values.size !in 1..MAX_TARGETS) return GrantRequest.Invalid
        val targets = values.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.toSet()
        return if (targets.size == values.size && targets.all { ServiceTarget.canonical(it) == it }) {
            GrantRequest.Valid(ServiceGrant(targets))
        } else {
            GrantRequest.Invalid
        }
    }
}

// why: Bound the reach and stored size of one service grant; split larger delegations into separately revocable keys.
private const val MAX_TARGETS = 32

// why: A delegated owner must fit in one small header even when the canonical owner is an email address.
private const val MAX_TARGET_LENGTH = 128
