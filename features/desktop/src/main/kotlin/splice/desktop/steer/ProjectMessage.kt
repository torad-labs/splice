package splice.desktop.steer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.HexFormat

/** The bridge signs the ordered values, not the spelling or property order of an HTTP object. */
@Serializable
public data class ProjectMessage(
    val action: String,
    val space: String,
    val target: String,
    val session: String,
    val id: String,
    val text: String,
    val signature: String,
    val card: ProjectCard? = null,
) {
    internal fun address() = ProjectAddress(space, target, session)

    internal fun fields(verb: String = action): List<String> {
        val domain = if (card == null) "splice-project/v1" else "splice-project-card/v1"
        return listOf(domain, verb, space, target, session, id, text) + card?.fields().orEmpty()
    }

    /** Send, hurry and cancel must all identify exactly the same original message. */
    internal fun digest(): String {
        val bytes = Json.encodeToString(fields("send")).encodeToByteArray()
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}

public sealed class ProjectResult {
    public data object Invalid : ProjectResult()
    public data object Unsigned : ProjectResult()
    public data object Conflict : ProjectResult()
    public data object Absent : ProjectResult()
}

/** Status never contains the message, the signature or the private token for the outstanding attempt. */
@Serializable
public data class ProjectReceipt(
    val id: String,
    val target: String,
    val delivery: String,
    val reason: String? = null,
    val retryAt: Long? = null,
    val card: String? = null,
) : ProjectResult()
