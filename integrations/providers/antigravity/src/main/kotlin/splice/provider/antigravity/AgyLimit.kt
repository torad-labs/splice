package splice.provider.antigravity

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** agy's whole message when the plan's quota is spent; it goes on with when the quota resets. */
private val QUOTA_SPENT = Regex("""^\W*Individual quota reached\.""")

// why: a reply that only discusses the quota is longer than agy's own two sentences about it.
private const val MAX_QUOTA_CHARS = 400

/** agy says that the plan's quota is spent as an ordinary message that ends the turn, not as an error. */
internal class AgyLimit {
    /** Whether [message], a whole Anthropic message, is agy's word that the quota is spent and nothing else. */
    fun isAll(message: JsonObject): Boolean {
        val block = (message["content"] as? JsonArray)?.singleOrNull() as? JsonObject
        val text = JsonScalars.str(block, TEXT_BLOCK) ?: return false
        return text.length <= MAX_QUOTA_CHARS && QUOTA_SPENT.containsMatchIn(text)
    }
}
