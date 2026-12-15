package splice.app.gym.protocol

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.app.gym.DECLARED_TOOLS
import splice.app.gym.DISALLOWED_CALLS
import splice.app.gym.DISALLOWED_EVENT
import splice.app.gym.ENFORCEMENT_MODE
import splice.app.gym.FILTERED_TOOLS
import splice.app.gym.LAST_STATUS
import splice.app.gym.MAX_ATTEMPT
import splice.app.gym.MAX_DECISION
import splice.app.gym.MAX_SAFE
import splice.app.gym.gymUuid
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.util.JsonScalars

private const val UPSTREAM_KIND = "upstream"
private const val TURN_COMPLETE = "turn_complete"
private const val TERMINAL = "terminal"

private val common = setOf("schema", "run_id", "episode_id", "producer_epoch", "event_id", "kind", "seq")
private val request = common + setOf("decision", "attempt", "request_id", "turn_id")
private val fields = mapOf(
    "request" to request,
    UPSTREAM_KIND to request + setOf("upstream_attempt", "transport", "status", "elapsed_ms"),
    TURN_COMPLETE to request + setOf("outcome", "usage"),
    TERMINAL to common + setOf("coverage", "last_seq", "request_count", "upstream_count", "turn_count"),
)
private val policyFields = setOf(GYM_TOOL_POLICY_DIGEST, DECLARED_TOOLS, FILTERED_TOOLS)
private val denialFields = setOf(GYM_TOOL_POLICY_DIGEST, ENFORCEMENT_MODE, DISALLOWED_CALLS)
private val withPolicy = mapOf(
    "request" to request + policyFields,
    UPSTREAM_KIND to fields.getValue(UPSTREAM_KIND),
    DISALLOWED_EVENT to request + denialFields,
    TURN_COMPLETE to fields.getValue(TURN_COMPLETE) + policyFields + DISALLOWED_CALLS,
    TERMINAL to fields.getValue(TERMINAL) + setOf(GYM_TOOL_POLICY_DIGEST, DISALLOWED_CALLS),
)
private val digestPattern = Regex("[a-f0-9]{64}")
private val usageKeys = setOf("input", "output", "cacheRead", "cacheWrite")
private val measured = setOf("ok", "empty")
private val outcomes = measured + setOf("stopped", "error")

internal data class RequestBinding(val turn: String, val decision: Long, val attempt: Long)

/** A borrowed line. Only identifiers and counters survive the call to accept. */
internal class EvidenceRecord(private val body: JsonObject) {
    val kind = text("kind")
    val mcpDenial = kind == DISALLOWED_EVENT && text("source") == "mcp"

    fun closed(digest: String?): Boolean {
        if (digest == null) return fields[kind] == body.keys
        val expected = if (mcpDenial) common + denialFields + "source" else withPolicy[kind]
        if (expected != body.keys) return false
        return kind == UPSTREAM_KIND || policyRecord(digest)
    }

    private fun policyRecord(digest: String): Boolean =
        when {
            text(GYM_TOOL_POLICY_DIGEST) != digest || !digestPattern.matches(digest) -> false
            mcpDenial -> text(ENFORCEMENT_MODE) == "refuse"
            kind == DISALLOWED_EVENT ->
                DisallowedToolCallMode.entries.any { it.name.lowercase() == text(ENFORCEMENT_MODE) }
            kind == TERMINAL -> number(DISALLOWED_CALLS) != null
            else -> validCounts()
        }

    private fun validCounts(): Boolean {
        val declared = number(DECLARED_TOOLS) ?: return false
        val filtered = number(FILTERED_TOOLS) ?: return false
        return filtered <= declared && (kind != TURN_COMPLETE || number(DISALLOWED_CALLS) != null)
    }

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
