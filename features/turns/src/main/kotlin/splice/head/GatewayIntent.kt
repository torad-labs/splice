package splice.head

import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.client.AGENT_HEADER
import splice.core.client.AgentConversationKey
import splice.core.client.ClientVersionParser
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.client.REQUEST_CLASS_AUXILIARY
import splice.core.client.REQUEST_CLASS_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.parse.AnthropicParse
import splice.core.turn.GATHERS_FOR_HEADER
import splice.core.util.JsonScalars
import splice.core.wire.AutoModeReviewMarker
import splice.head.round.AskedSilence

/** A shared provider session can carry several independent conversations. */
internal class ConversationOwner(headers: Headers) {
    val child = headers.contains(AGENT_HEADER) || headers.contains(PARENT_AGENT_HEADER)
    private val agent = headers[AGENT_HEADER]?.takeIf(String::isNotBlank)
    private val parent = headers[PARENT_AGENT_HEADER]

    fun key(session: String?): String? {
        if (!child) return session
        return AgentConversationKey.of(session.orEmpty(), agent ?: "parent:" + parent.orEmpty())
    }
}

/** Claims identify a conversation within an authenticated caller. Neither claim wins a disagreement.
 * A side request may need the current route, but it cannot change it or accept input for the parent. */
public class GatewayIntent(headers: Headers, body: JsonObject, public val counting: Boolean = false) {
    private val supplied = headers.getAll(SESSION_HEADER).orEmpty()
    internal val claims: List<String> = (supplied + listOfNotNull(AnthropicParse.sessionId(body)))
        .filter(String::isNotBlank).distinct()
    internal val ambiguous: Boolean = supplied.size > 1 || supplied.any(String::isBlank) || claims.size > 1
    public val session: String? = claims.singleOrNull()?.takeUnless { ambiguous }
    private val owner = ConversationOwner(headers)
    public val child: Boolean = owner.child
    public val review: Boolean = AutoModeReviewMarker.matchesRequest(body)
    internal val conversation: Boolean = !counting && !ambiguous && !review && !ModelProbe().matches(body) &&
        headers[GATHERS_FOR_HEADER].isNullOrBlank() && !AskedSilence().suggestion(body) && !sideQuestion(headers, body)
    public val main: Boolean = conversation && !child

    // A child can pause for tools, but may never join the parent's mailbox or resend ledger.
    internal val conversationId: String? = if (conversation) owner.key(session) else null

    // A normal Claude Code conversation can also have every tool disabled, and Claude Code 2.1.330 makes some thirty
    // kinds of request beside a conversation with no tools and an instruction of their own (a prompt hook's check, a
    // fetched page's summary, a session's name): no rule over the body tells the two apart. Claude Code does, in its
    // request class, so where a request carries one its word decides. A session that sends none (an older Claude Code,
    // or one no splice launch started) is read by the instructions known here.
    private fun sideQuestion(headers: Headers, body: JsonObject): Boolean {
        if (!(body["tools"] as? JsonArray).isNullOrEmpty()) return false
        if (ClientVersionParser().fromUserAgent(headers[HttpHeaders.UserAgent]) == null) return false
        val said = headers[REQUEST_CLASS_HEADER]?.trim()?.lowercase().orEmpty()
        if (said.isNotEmpty()) return said in sideClasses
        val system = body["system"]
        val instruction = if (system is JsonArray) {
            system.mapNotNull { JsonScalars.str(it as? JsonObject, "text") }.joinToString("\n")
        } else {
            JsonScalars.strOrEmpty(system)
        }
        return sideInstruction.containsMatchIn(instruction)
    }
}

public class ModelProbe {
    public fun matches(body: JsonObject): Boolean =
        JsonScalars.long(body, "max_tokens") == 1L && JsonScalars.str(body, "stream") != "true"
}

/** The request classes of a request beside a conversation: the documented one, and the one the 2.1.330 client also
 *  sends for an answer it gives beside the conversation. */
private val sideClasses = setOf(REQUEST_CLASS_AUXILIARY, "side_reply")

private val sideInstruction = Regex(
    """(?im)^\s*(?:Write a short summary label describing what these tool calls|""" +
        """You are evaluating a hook in Claude Code\b|""" +
        """Generate a (?:short|concise|brief)[^\n]{0,80}title [^\n]{0,80}(?:session|conversation|chat)\b)""",
)
