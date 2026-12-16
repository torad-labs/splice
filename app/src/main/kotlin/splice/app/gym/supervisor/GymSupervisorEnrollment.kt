package splice.app.gym.supervisor

import splice.app.gym.NATIVE
import splice.app.gym.gymUuid
import splice.app.gym.protocol.HandoffEpisode
import splice.app.gym.protocol.HandoffGrant
import splice.app.gym.protocol.HandoffInbound
import splice.app.gym.protocol.HandoffOutbound
import splice.app.gym.protocol.HandoffTarget
import splice.core.turn.GYM_SCHEMA
import splice.daemonclient.http.GymEnrollIdentity
import splice.daemonclient.http.GymEnrollPrincipal
import splice.daemonclient.http.GymEnrollReceipt
import splice.daemonclient.http.GymEnrollRequest
import java.util.UUID

private val reasonCode = Regex("[a-z0-9_]{1,64}")

/** One launch owner, one producer epoch, a fresh session for each admitted episode. */
internal class GymSupervisorEnrollment(
    private val config: GymSupervisorConfig,
    private val principal: GymEnrollPrincipal,
    private val inference: String,
    private val owner: String,
) {
    private var pinnedEpoch: String? = null

    fun admit(ready: HandoffInbound.Ready): GymEnrollRequest? {
        if (!config.scope.admit(ready.runId, ready.episodeId, ready.ordinal)) return null
        val identity = GymEnrollIdentity(ready.runId, ready.episodeId, UUID.randomUUID().toString(), owner)
        return GymEnrollRequest(
            identity,
            principal,
            ProcessHandle.current().pid(),
            config.queueCapacity,
            NATIVE,
            toolPolicy = config.scope.toolPolicy(ready.episodeId),
        )
    }

    fun refusal(identity: GymEnrollIdentity, receipt: GymEnrollReceipt): String? {
        return when {
            !matches(identity, receipt) -> "invalid_receipt"
            !gymUuid.matches(receipt.producerEpoch) -> "invalid_epoch"
            pinnedEpoch != null && pinnedEpoch != receipt.producerEpoch -> "producer_epoch_changed"
            else -> {
                pinnedEpoch = receipt.producerEpoch
                null
            }
        }
    }

    private fun matches(identity: GymEnrollIdentity, receipt: GymEnrollReceipt): Boolean = listOf(
        receipt.runId == identity.runId,
        receipt.episodeId == identity.episodeId,
        receipt.schema == GYM_SCHEMA,
        receipt.ingress == NATIVE,
        receipt.proof.isNotBlank(),
        if (receipt.supported) receipt.reason == null else reasonCode.matches(receipt.reason.orEmpty()),
    ).all { it }

    fun frame(identity: GymEnrollIdentity, receipt: GymEnrollReceipt): HandoffOutbound {
        val episode = HandoffEpisode(identity.runId, identity.episodeId)
        val reason = receipt.reason
        if (reason != null) return HandoffOutbound.Unsupported(episode, reason)
        val target = HandoffTarget(config.serverOrigin, config.command, identity.sessionId)
        return HandoffOutbound.Grant(episode, target, HandoffGrant(owner, receipt.proof, inference))
    }
}
