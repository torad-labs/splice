package splice.desktop.steer

import splice.provider.antigravity.door.DoorInput
import splice.provider.antigravity.door.DoorInputResult

/** Lookup on the serving provider, never a second pool or an ID inferred from the active window. */
public fun interface ActiveDesktopInput {
    public fun forSession(session: String): DoorInput?

    /** One snapshot distinguishes absence from competing owners. */
    public fun matches(session: String): List<DoorInput> = listOfNotNull(forSession(session))
}

/** Force is an explicit human instruction. The v1 signature alone can never interrupt a prompt. */
public data class SteerIntent(
    public val session: String,
    public val priority: String,
    public val signature: String,
    public val gatewayTurn: String? = null,
) {
    internal val withdraw: Boolean get() = priority == "withdraw"

    internal fun recipient(paths: SignedSteerPaths?, target: String) = NativeRecipient(paths, target, session)

    internal fun valid(verifier: SignedSteerVerifier, target: String, id: String, text: String): Boolean {
        if (session.isBlank() || priority !in setOf("next", "now", "withdraw")) return false
        val fields = if (gatewayTurn == null) {
            listOf("splice-cowork/v2", target, session, id, text, priority)
        } else {
            if (gatewayTurn.isBlank()) return false
            listOf("splice-cowork/v3", target, session, id, text, priority, gatewayTurn)
        }
        return verifier.verifyFields(fields, signature)
    }
}

internal class GatewaySteer(private val paths: SignedSteerPaths?, private val gateway: ActiveDesktopInput?) {
    fun deliveryAliases(target: String, intent: SteerIntent?): Set<String> =
        if (intent == null) paths?.resolveAliases(target) ?: setOf(target) else setOf(target, intent.session)

    fun delivery(entry: AcceptedSteer, recent: Boolean): SteerDelivery {
        if (recent) return SteerDelivery.HANDED
        val alive = gateway?.matches(requireNotNull(entry.owner)).orEmpty().any { it.owns(entry.id) }
        return if (alive) SteerDelivery.HANDED else SteerDelivery.UNKNOWN
    }
}

internal class GatewayMessage(
    private val target: String,
    private val id: String,
    private val text: String,
    private val intent: SteerIntent,
) {
    val aliases = setOf(target, intent.session)
    val inactive = SteerSubmission.NotActive(id, target)

    fun withoutPort(known: SteerSubmission?, ambiguous: Boolean): SteerSubmission? = when {
        known != null -> known
        ambiguous -> SteerSubmission.Ambiguous(id, target)
        intent.withdraw || intent.gatewayTurn != null -> inactive
        else -> null
    }

    fun update(port: DoorInput, turn: String, previous: SteerSubmission): SteerSubmission {
        if (!previous.pendingGateway()) return previous
        if (intent.priority == "now" && previous is SteerSubmission.Duplicate) {
            val effect = port.hurry(id, turn, pinned = intent.gatewayTurn != null)
            return previous.copy(effect = effect?.name?.lowercase() ?: "unchanged")
        }
        if (intent.withdraw && port.withdraw(id)) return missed()
        return previous
    }

    fun offer(
        port: DoorInput,
        turn: String,
        claim: SteerSubmission.Handed,
        complete: SteerReceiptListener,
    ): SteerSubmission {
        val effect = port.offer(id, text, intent.priority == "now", turn) { result ->
            val delivery = when (result) {
                DoorInputResult.ENTERED -> SteerDelivery.ENTERED
                DoorInputResult.MISSED -> SteerDelivery.MISSED
                DoorInputResult.UNKNOWN -> SteerDelivery.UNKNOWN
            }
            complete(delivery)
        }
        if (effect != null) return claim.copy(effect = effect.name.lowercase())
        complete(SteerDelivery.MISSED)
        return missed()
    }

    private fun missed() = SteerSubmission.Duplicate(id, target, SteerDelivery.MISSED, gateway = true)
}
