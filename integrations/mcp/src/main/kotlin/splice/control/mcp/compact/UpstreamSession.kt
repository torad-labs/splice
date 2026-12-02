package splice.control.mcp.compact

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.util.concurrent.atomic.AtomicReference

// why: upstreams that answer a lost session with a JSON-RPC error instead of HTTP 404/400 word it in these ways.
private val STALE_SESSION_MESSAGE = Regex(
    """\b(?:invalid|unknown|no valid) session|\bsession (?:id )?(?:not found|(?:has )?expired|terminated|closed)""",
    RegexOption.IGNORE_CASE,
)

internal fun interface ReplacementHandshake {
    suspend operator fun invoke(): UpstreamSession?
}

// Each successful handshake is a separate generation, even when the upstream reuses its id.
internal class UpstreamSession(val serverName: String, val upstreamSessionId: String?) {
    // The one attempt to replace this generation, shared by every caller rejected on it; it lives and dies with it.
    private val replacement = AtomicReference<CompletableDeferred<UpstreamSession?>?>(null)

    suspend fun replaceOnce(attempt: ReplacementHandshake): UpstreamSession? {
        val mine = CompletableDeferred<UpstreamSession?>()
        val leader = replacement.compareAndExchange(null, mine)
        if (leader != null) return leader.await()
        var fresh: UpstreamSession? = null
        try {
            fresh = attempt()
            return fresh
        } finally {
            // Cancellation propagates to the leader; other callers see the unsuccessful attempt.
            mine.complete(fresh)
        }
    }

    fun rejected(
        id: JsonElement,
        reply: CompactHttpReply,
        rpc: JsonObject?,
    ): Boolean {
        val lostByStatus = reply.status == HttpStatus.BAD_REQUEST || reply.status == HttpStatus.NOT_FOUND
        val answered = rpc?.get("id") ?: JsonNull
        val lostByMessage = JsonScalars.str(rpc?.get("error") as? JsonObject, "message")
            ?.takeIf { answered == JsonNull || answered == id }
            ?.let { STALE_SESSION_MESSAGE.containsMatchIn(it) } == true
        return upstreamSessionId != null && (lostByStatus || lostByMessage)
    }
}
