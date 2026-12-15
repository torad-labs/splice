package splice.head.observe

import io.ktor.http.Headers
import splice.core.client.AGENT_HEADER
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.MOD_PROOF_HEADER
import splice.core.client.PARENT_AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.turn.GymHeaders
import splice.upstream.transport.HeaderRedaction

private val nonCredentials = setOf(SESSION_HEADER, GymHeaders.CLIENT_ATTEMPT, GymHeaders.DECISION)

/** Match turn credentials against outward metadata without exposing them through the observation port. */
public class ObservedCredentials internal constructor(headers: Headers) {
    private val words = headers.entries().flatMap { (name, values) ->
        // Private numeric ordinals are not credentials. Treating "1" as a secret would erase
        // unrelated session IDs and model names from existing mod events.
        if (name.lowercase() !in nonCredentials && HeaderRedaction.isSecret(name)) {
            values.flatMap { fragments(name, it) }
        } else {
            emptyList()
        }
    }.filter(String::isNotBlank).toSet()

    private val proof = headers.getAll(MOD_PROOF_HEADER)?.singleOrNull()?.takeIf {
        !headers.contains(AGENT_HEADER) && !headers.contains(PARENT_AGENT_HEADER) &&
            headers.getAll(LAUNCH_OWNER_HEADER)?.size == 1
    }
    private val session = if (proof == null) null else headers.getAll(SESSION_HEADER)?.singleOrNull()

    /** Missing, repeated or conflicting identity, including an agent sharing the main session, proves nothing. */
    public fun provesLaunch(expected: String, sessionId: String): Boolean = proof == expected && session == sessionId

    public fun containsIn(text: String): Boolean = words.any { it in text }

    private fun fragments(name: String, value: String): List<String> = when {
        name.contains("cookie", ignoreCase = true) ->
            listOf(value) + value.split(';').map { it.substringAfter('=', "").trim().trim('"') }
        name.contains("authorization", ignoreCase = true) ->
            listOf(value, value.substringAfter(' ', "").trim())
        else -> listOf(value)
    }
}
