package splice.server.keys

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.server.BROWSER_SOURCE
import splice.server.DelegationDenial
import splice.server.DelegationVerdict
import splice.server.KeyVerdict
import splice.server.SIGNIN_SOURCE
import splice.server.ServerKey
import splice.server.ServiceGrant
import splice.server.ServiceTarget
import splice.server.TurnPrincipal

@Serializable
internal data class KeyFile(val keys: List<ServerKey> = emptyList()) {
    /** Older files have no generations. Their existing issuance order is stable until the next committed write. */
    fun indexed(): KeyState {
        var generation = keys.maxOfOrNull { it.generation ?: 0L } ?: 0L
        val indexed = keys.associate { key ->
            val row = if (key.source != BROWSER_SOURCE && key.generation == null) {
                key.copy(generation = ++generation)
            } else {
                key
            }
            key.hash to row
        }
        return KeyState(indexed)
    }
}

@Serializable
internal data class KeyStatus(
    val live: Boolean,
    @SerialName("active_generation") val activeGeneration: Long?,
    @SerialName("revoked_at") val revokedAt: Long?,
)

internal fun interface KeyStatusLookup {
    operator fun invoke(person: String): KeyStatus
}

/** One immutable view of committed keys. Generation numbers are public ordinals, never derived from credentials. */
internal class KeyState(val byHash: Map<String, ServerKey>) {
    private val scan = ImportedKeyScan(byHash)
    private val people = byHash.values.filter(ServerKey::ordinary).groupBy(ServerKey::person)
    val nextGeneration: Long = (byHash.values.maxOfOrNull { it.generation ?: 0L } ?: 0L) + 1

    fun heldIn(text: String, mint: KeyMint): Boolean = scan.heldIn(text, mint)

    fun verdict(hash: String, now: Long): KeyVerdict {
        val key = byHash[hash]?.takeIf(ServerKey::ordinary) ?: return KeyVerdict.Unknown
        return key.refusalAt(now) ?: KeyVerdict.Admitted(key)
    }

    fun status(person: String, now: Long): KeyStatus {
        val keys = people[person].orEmpty()
        val active = keys.asSequence().filter { it.refusalAt(now) == null }.mapNotNull { it.generation }.maxOrNull()
        return KeyStatus(active != null, active, keys.mapNotNull { it.revokedAt }.maxOrNull())
    }

    fun delegation(hash: String, targets: List<String>, now: Long): DelegationVerdict {
        val actor = byHash[hash]
        val target = targets.singleOrNull()?.let(ServiceTarget::canonical)
        return when {
            actor == null || !liveActor(actor, now) -> DelegationVerdict.Refused(DelegationDenial.NoKey)
            actor.service == null -> DelegationVerdict.Refused(DelegationDenial.NotService)
            target == null -> DelegationVerdict.Refused(DelegationDenial.InvalidTarget)
            !canAct(actor.service, target, now) -> DelegationVerdict.Refused(DelegationDenial.UnavailableTarget)
            else -> DelegationVerdict.Granted(TurnPrincipal.Delegated(actor, target))
        }
    }

    private fun liveActor(key: ServerKey, now: Long): Boolean =
        key.source != BROWSER_SOURCE && key.refusalAt(now) == null

    private fun canAct(grant: ServiceGrant, person: String, now: Long): Boolean =
        grant.allows(person) && people[person].orEmpty().any { it.refusalAt(now) == null }

    /** The first use and the revocations it causes become durable together. */
    fun rotated(newer: ServerKey, now: Long): Map<String, ServerKey>? {
        val elders = byHash.filterValues { isElder(it, newer, now) }
        if (elders.isEmpty()) return null
        val retired = elders.mapValues { (_, key) -> key.copy(revokedAt = now, supersededBy = newer.prefix) }
        return byHash + retired + (newer.hash to newer.copy(lastUsedAt = now))
    }

    private fun isElder(key: ServerKey, newer: ServerKey, now: Long): Boolean {
        if (key.source != SIGNIN_SOURCE) return false
        if (key.device != newer.device || key.person != newer.person) return false
        return checkNotNull(key.generation) < checkNotNull(newer.generation) && key.refusalAt(now) == null
    }
}
