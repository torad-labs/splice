package splice.desktop.steer

import splice.provider.antigravity.door.DoorInput

/** Lookup on the serving provider, never a second pool or an ID inferred from the active window. */
public fun interface ActiveDesktopInput {
    public fun forSession(session: String): DoorInput?
}

/** Force is an explicit human instruction. The v1 signature alone can never interrupt a prompt. */
public data class SteerIntent(
    public val session: String,
    public val priority: String,
    public val signature: String,
) {
    internal fun valid(verifier: SignedSteerVerifier, target: String, id: String, text: String): Boolean =
        session.isNotBlank() && priority in setOf("next", "now", "withdraw") &&
            verifier.verifyFields(listOf("splice-cowork/v2", target, session, id, text, priority), signature)
}
