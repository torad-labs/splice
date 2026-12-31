package splice.desktop.steer

import java.util.UUID

/** A shared session key can open a poll. Only the named chat's registered CLI can take signed v2 text. */
internal class NativeRecipient(
    private val paths: SignedSteerPaths?,
    private val target: String,
    val session: String,
) {
    val ticket = NATIVE_STEER_RECEIPT_PREFIX + UUID.randomUUID()

    fun owns(poll: ProjectPoll?): Boolean {
        val file = paths?.boundFile(target, session) ?: return false
        return poll?.owns(file, session) == true
    }
}

internal const val NATIVE_STEER_RECEIPT_PREFIX = "native:"
