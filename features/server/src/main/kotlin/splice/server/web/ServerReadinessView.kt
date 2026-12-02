package splice.server.web

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolReadinessEvidence

@Serializable
internal data class ServerReadinessView(val ready: Boolean, val draining: Boolean, val pools: List<PoolReadinessView>)

@Serializable
internal data class PoolReadinessView(
    val provider: String?,
    val ready: Boolean,
    val members: List<MemberReadinessView>,
) {
    internal object Projection {
        fun of(evidence: PoolReadinessEvidence): PoolReadinessView {
            val pool = evidence.snapshot
            val members = pool.members.map(MemberReadinessView.Projection::of)
            return PoolReadinessView(
                pool.provider.takeIf(ReadinessLabels::label),
                members.any {
                    it.readiness == MemberReadiness.Ready && (!evidence.modelAware || !it.models.isNullOrEmpty())
                },
                members,
            )
        }
    }
}

@Serializable
internal data class MemberReadinessView(
    val name: String?,
    val generation: Long,
    val readiness: MemberReadiness,
    val healthy: Boolean,
    val models: List<String>?,
) {
    internal object Projection {
        fun of(member: PoolMemberObservation): MemberReadinessView = MemberReadinessView(
            member.probe.identity.config.name.takeIf(ReadinessLabels::label),
            member.probe.identity.generation,
            when {
                !member.probe.checked -> MemberReadiness.NotChecked
                member.probe.ready -> MemberReadiness.Ready
                else -> MemberReadiness.Down
            },
            member.probe.healthy,
            member.models?.let { rows ->
                val ids = rows.map { it.id }.filter(ReadinessLabels::model).distinct()
                ids.takeIf { it.isNotEmpty() || rows.isEmpty() }
            },
        )
    }
}

@Serializable
internal enum class MemberReadiness {
    @SerialName("not_checked")
    NotChecked,

    @SerialName("down")
    Down,

    @SerialName("ready")
    Ready,
}

/** IDs, not URLs, prose, credentials from configuration, or provider-supplied public row fields. */
private object ReadinessLabels {
    private val plain = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    private val modelId = Regex("[A-Za-z0-9][A-Za-z0-9._:+@-]*(/[A-Za-z0-9][A-Za-z0-9._:+@-]*)*")

    fun label(value: String): Boolean = plain.matches(value)

    fun model(value: String): Boolean = value.length <= MODEL_ID_MAX && modelId.matches(value)
}

// why: bound the data in this status-only response while leaving room for provider-qualified model IDs.
private const val MODEL_ID_MAX = 255
