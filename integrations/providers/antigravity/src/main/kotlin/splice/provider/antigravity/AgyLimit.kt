package splice.provider.antigravity

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import kotlin.time.Duration

/** agy's whole message when the plan's quota is spent; it goes on with when the quota resets. */
private val QUOTA_SPENT = Regex("""^\W*Individual quota reached\.""")

// why: a reply that only discusses the quota is longer than agy's own two sentences about it.
private const val MAX_QUOTA_CHARS = 400

private const val AGY_QUOTA_RESET_PREFIX = "Individual quota reached. Please upgrade your subscription to increase your limits. " +
    "Resets in "

/** agy says that the plan's quota is spent as an ordinary message that ends the turn, not as an error. */
internal class AgyLimit {
    // A leading chunk may be part of an ordinary answer. Only hold a possible agy notice until
    // the next chunk rules it out or the matching terminal frame confirms the entire notice.
    fun possible(text: String): Boolean {
        if (text.length > MAX_QUOTA_CHARS) return false
        val body = text.trimStart().removePrefix("⚠").trimStart()
        return AGY_QUOTA_RESET_PREFIX.startsWith(body) || body.startsWith(AGY_QUOTA_RESET_PREFIX)
    }

    fun reset(text: String): Duration? {
        val body = text.trim().removePrefix("⚠").trimStart()
        if (!body.startsWith(AGY_QUOTA_RESET_PREFIX) || !body.endsWith('.')) return null
        val duration = body.removePrefix(AGY_QUOTA_RESET_PREFIX).removeSuffix(".")
        return Duration.parseOrNull(duration)?.takeIf { it.isFinite() && it.isPositive() }
    }

    /** Whether [message], a whole Anthropic message, is agy's word that the quota is spent and nothing else. */
    fun isAll(message: JsonObject): Boolean {
        val block = (message["content"] as? JsonArray)?.singleOrNull() as? JsonObject
        val text = JsonScalars.str(block, TEXT_BLOCK) ?: return false
        return text.length <= MAX_QUOTA_CHARS && QUOTA_SPENT.containsMatchIn(text)
    }
}
