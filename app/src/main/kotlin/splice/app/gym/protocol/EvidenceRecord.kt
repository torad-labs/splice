package splice.app.gym.protocol

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.app.gym.LAST_STATUS
import splice.app.gym.MAX_ATTEMPT
import splice.app.gym.MAX_DECISION
import splice.app.gym.MAX_SAFE
import splice.app.gym.gymUuid
import splice.core.util.JsonScalars

private val common = setOf("schema", "run_id", "episode_id", "producer_epoch", "event_id", "kind", "seq")
private val request = common + setOf("decision", "attempt", "request_id", "turn_id")
private val fields = mapOf(
    "request" to request,
    "upstream" to request + setOf("upstream_attempt", "transport", "status", "elapsed_ms"),
    "turn_complete" to request + setOf("outcome", "usage"),
    "terminal" to common + setOf("coverage", "last_seq", "request_count", "upstream_count", "turn_count"),
)
private val usageKeys = setOf("input", "output", "cacheRead", "cacheWrite")
private val measured = setOf("ok", "empty")
private val outcomes = measured + setOf("stopped", "error")

internal data class RequestBinding(val turn: String, val decision: Long, val attempt: Long)

/** A borrowed line. Only identifiers and counters survive the call to accept. */
internal class EvidenceRecord(private val body: JsonObject) {
    val kind = text("kind")

    fun closed(): Boolean = fields[kind] == body.keys

    fun text(key: String): String = JsonScalars.strIfString(body[key])

    fun number(key: String): Long? = number(body, key)

    private fun number(source: JsonObject, key: String): Long? {
        val value = (source[key] as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
        return value.content.toLongOrNull()?.takeIf { it in 0..MAX_SAFE && it.toString() == value.content }
    }

    fun binding(): RequestBinding? {
        val turn = text("turn_id")
        val decision = number("decision") ?: return null
        val attempt = number("attempt") ?: return null
        return RequestBinding(turn, decision, attempt).takeIf {
            gymUuid.matches(turn) && decision in 1..MAX_DECISION && attempt in 1..MAX_ATTEMPT
        }
    }

    fun validSend(): Boolean {
        val absent = body["status"] == JsonNull
        val status = number("status")
        return number("elapsed_ms") != null && when (text("transport")) {
            "http" -> absent || (status != null && status in 100..LAST_STATUS)
            "ws" -> absent
            else -> false
        }
    }

    fun validEnd(): Boolean {
        val outcome = text("outcome")
        val usage = body["usage"]
        if (usage == JsonNull) return outcome in outcomes
        return usage is JsonObject && outcome in measured && validUsage(usage)
    }

    private fun validUsage(usage: JsonObject): Boolean {
        if (usage.keys != usageKeys) return false
        val counts = usageKeys.associateWith { number(usage, it) ?: return false }
        return counts.getValue("cacheRead") + counts.getValue("cacheWrite") <= counts.getValue("input")
    }
}
