package splice.desktop.steer

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.Utf8Digest

private const val PEER_STEER_DIGEST_CHARS = 32

/** The same ID and words on the live and journal paths. The ID distinguishes identical sends. */
internal class DesktopProjectMail(
    val peer: String,
    val id: String,
    val sender: String,
    text: String,
    title: String? = null,
    // The live notification can precede the journal append. Recovery already has the exact row.
    var seq: Long? = null,
) {
    val steerId = "peer-" + Utf8Digest().of("$peer\u0000$id").take(PEER_STEER_DIGEST_CHARS)
    val formatted = "Message from the session $sender (mail $id):\n\n$text"

    // Old steers used the peer ID; old wakes and some recovered steers used the registered display title.
    // Only use those untagged forms when a persisted receipt for this exact ID binds the matching digest.
    val formats = listOf(formatted) + listOfNotNull(sender, title).distinct().map {
        "Message from the session $it:\n\n$text"
    }
}

internal data class ProjectSteerHandoff(val text: String, val priorPrompts: Int = 0, val enteredAt: Long? = null)

internal class DesktopJournalMail {
    private val address = Regex("[A-Za-z0-9_.@-]+")
    private val messageId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

    /** The registered name can be a display title. The authenticated envelope carries the original peer ID. */
    fun read(peer: String, item: JsonObject): DesktopProjectMail? {
        val from = verifiedSender(item) ?: return null
        val id = JsonScalars.str(item, "id")?.takeIf(messageId::matches) ?: return null
        val text = JsonScalars.str(item, "text") ?: return null
        val title = JsonScalars.str(from, "name")
        val sender = JsonScalars.str(from, "claimedName")?.takeIf(address::matches)
            ?: title?.takeIf(address::matches)
            ?: JsonScalars.str(from, "sessionId")?.takeIf(address::matches)
            ?: return null
        return JsonScalars.long(item, "seq")?.let { seq -> DesktopProjectMail(peer, id, sender, text, title, seq) }
    }

    private fun verifiedSender(item: JsonObject): JsonObject? = (item["from"] as? JsonObject)?.takeIf {
        JsonScalars.str(item, "auth") == "token" && JsonScalars.str(it, "check") == "registered"
    }
}
