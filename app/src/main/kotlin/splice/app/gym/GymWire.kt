package splice.app.gym

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.GYM_SCHEMA
import splice.core.turn.GYM_TOOL_POLICY_DIGEST
import splice.core.turn.GymOutcome
import splice.core.turn.GymTransport
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.util.JsonWire
import java.util.UUID

// Reserve one of the v1 reader's 262144 records for the terminal.
internal const val MAX_DATA = 262_143

// A single request still needs a start and completion beside its sends.
internal const val MAX_UPSTREAM = MAX_DATA - 2

// The reader limits each UTF-8 record including its newline to 16 KiB.
internal const val GYM_LINE_BYTES = 16 * 1024

// Largest integer that remains exact for JavaScript consumers.
internal const val MAX_SAFE = 9_007_199_254_740_991L

// HTTP status codes end at the last server error.
internal const val LAST_STATUS = 599

internal const val DECLARED_TOOLS = "declared_tools_count"
internal const val FILTERED_TOOLS = "filtered_tools_count"
internal const val DISALLOWED_CALLS = "disallowed_calls_count"
internal const val DISALLOWED_EVENT = "disallowed_tool_call"
internal const val ENFORCEMENT_MODE = "enforcement_mode"

internal data class GymStream(
    val run: String,
    val episode: String,
    val epoch: String,
    val toolPolicyDigest: String? = null,
) {
    fun fields(target: JsonObjectBuilder): Unit = with(target) {
        put("schema", GYM_SCHEMA)
        put("run_id", run)
        put("episode_id", episode)
        put("producer_epoch", epoch)
    }
}

/** Only typed, content-free facts may enter the queue. Neither credentials nor request objects are retained. */
internal data class GymRequest(val id: String, val decision: Int, val attempt: Int) {
    private val turn = UUID.randomUUID().toString()

    fun fields(target: JsonObjectBuilder): Unit = with(target) {
        put("request_id", id)
        put("turn_id", turn)
        put("decision", decision)
        put("attempt", attempt)
    }
}

internal sealed class GymFact {
    abstract val kind: String
    abstract fun fields(target: JsonObjectBuilder)

    protected fun counts(target: JsonObjectBuilder, metrics: ToolSurfaceTurnMetrics) {
        target.put(DECLARED_TOOLS, metrics.declaredToolsCount)
        target.put(FILTERED_TOOLS, metrics.filteredToolsCount)
    }

    class Start(private val metrics: ToolSurfaceTurnMetrics?) : GymFact() {
        override val kind = "request"
        override fun fields(target: JsonObjectBuilder) {
            metrics?.let { counts(target, it) }
        }
    }

    class Denied(private val mode: DisallowedToolCallMode, private val count: Int) : GymFact() {
        override val kind = DISALLOWED_EVENT
        override fun fields(target: JsonObjectBuilder) {
            target.put(ENFORCEMENT_MODE, mode.name.lowercase())
            target.put(DISALLOWED_CALLS, count)
        }
    }

    class Send(val ordinal: Int, val transport: GymTransport, val status: Int?, val elapsed: Long) : GymFact() {
        override val kind = "upstream"
        override fun fields(target: JsonObjectBuilder) {
            target.put("upstream_attempt", ordinal)
            target.put("transport", transport.name.lowercase())
            val code = status?.takeIf { transport == GymTransport.HTTP && it in 100..LAST_STATUS }
            target.put("status", JsonPrimitive(code))
            target.put("elapsed_ms", elapsed.coerceIn(0L, MAX_SAFE))
        }
    }

    class End(
        val outcome: GymOutcome,
        val usage: ObservedUsage?,
        private val metrics: ToolSurfaceTurnMetrics?,
        private val denied: Int,
    ) : GymFact() {
        override val kind = "turn_complete"
        override fun fields(target: JsonObjectBuilder) {
            target.put("outcome", outcome.name.lowercase())
            target.put("usage", measured() ?: JsonNull)
            if (metrics != null) {
                counts(target, metrics)
                target.put(DISALLOWED_CALLS, denied)
            }
        }

        private fun measured(): JsonObject? {
            val value = usage?.takeIf { outcome == GymOutcome.OK || outcome == GymOutcome.EMPTY } ?: return null
            val counts = listOf(value.input, value.output, value.cacheRead, value.cacheCreation)
            if (counts.any { it !in 0..MAX_SAFE } || value.cacheRead + value.cacheCreation > value.input) return null
            return buildJsonObject {
                put("input", value.input)
                put("output", value.output)
                put("cacheRead", value.cacheRead)
                put("cacheWrite", value.cacheCreation)
            }
        }
    }

    class Seal(
        val coverage: String,
        val requests: Int,
        val upstreams: Int,
        val turns: Int,
        private val denied: Int?,
    ) : GymFact() {
        override val kind = "terminal"
        override fun fields(target: JsonObjectBuilder) {
            target.put("coverage", coverage)
            target.put("request_count", requests)
            target.put("upstream_count", upstreams)
            target.put("turn_count", turns)
            denied?.let { target.put(DISALLOWED_CALLS, it) }
        }
    }
}

internal class GymTicket(val seq: Int, val request: GymRequest?, val fact: GymFact) {
    fun line(stream: GymStream): ByteArray? {
        val json = buildJsonObject {
            stream.fields(this)
            put("event_id", UUID.randomUUID().toString())
            put("seq", seq)
            put("kind", fact.kind)
            request?.fields(this)
            if (request == null && fact is GymFact.Denied) put("source", "mcp")
            if (fact !is GymFact.Send) stream.toolPolicyDigest?.let { put(GYM_TOOL_POLICY_DIGEST, it) }
            fact.fields(this)
            if (fact is GymFact.Seal) put("last_seq", seq)
        }
        return (JsonWire.string(json) + "\n").encodeToByteArray().takeIf { it.size <= GYM_LINE_BYTES }
    }
}
