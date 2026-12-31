package splice.desktop.steer

import java.util.UUID

/** A shared session key can open a poll. Only the named chat's registered CLI can take signed v2 text. */
internal class NativeRecipient(
    private val paths: SignedSteerPaths?,
    private val target: String,
    val session: String,
) {
    val ticket = NativeReceipt.issue()

    fun owns(poll: ProjectPoll?): Boolean {
        val file = paths?.boundFile(target, session) ?: return false
        return poll?.owns(file, session) == true
    }
}

/** The mod already echoes the delivery ID verbatim. Keep the public ID out of the receipt capability. */
internal object NativeReceipt {
    private const val PREFIX = "native:"

    fun issue(): String = PREFIX + UUID.randomUUID()

    fun resolve(id: String, accepted: Map<String, AcceptedSteer>): String? {
        if (!id.startsWith(PREFIX)) return id
        return accepted.values.singleOrNull { it.ticket == id }?.id
    }
}
