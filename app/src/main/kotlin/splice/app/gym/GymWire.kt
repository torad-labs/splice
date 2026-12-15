package splice.app.gym

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.turn.GymOutcome
import splice.core.turn.GymTransport
import splice.core.turn.ObservedUsage
import java.util.UUID

internal const val GYM_SCHEMA = "splice.gym-requests.v1"

// Reserve one of the v1 reader's 262144 records for the terminal.
internal const val MAX_DATA = 262_143

// A single request still needs a start and completion beside its sends.
internal const val MAX_UPSTREAM = MAX_DATA - 2

// The reader limits each UTF-8 record including its newline to 16 KiB.
internal const val GYM_LINE_BYTES = 16 * 1024

// Largest integer that remains exact for JavaScript consumers.
private const val MAX_SAFE = 9_007_199_254_740_991L

// HTTP status codes end at the last server error.
private const val LAST_STATUS = 599

internal data class GymStream(val run: String, val episode: String, val epoch: String) {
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

    data object Start : GymFact() {
        override val kind = "request"
        override fun fields(target: JsonObjectBuilder) = Unit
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

    class End(val outcome: GymOutcome, val usage: ObservedUsage?) : GymFact() {
        override val kind = "turn_complete"
        override fun fields(target: JsonObjectBuilder) {
            target.put("outcome", outcome.name.lowercase())
            target.put("usage", measured() ?: JsonNull)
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

    class Seal(val coverage: String, val requests: Int, val upstreams: Int, val turns: Int) : GymFact() {
        override val kind = "terminal"
        override fun fields(target: JsonObjectBuilder) {
            target.put("coverage", coverage)
            target.put("request_count", requests)
            target.put("upstream_count", upstreams)
            target.put("turn_count", turns)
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
            fact.fields(this)
            if (fact is GymFact.Seal) put("last_seq", seq)
        }
        return (json.toString() + "\n").encodeToByteArray().takeIf { it.size <= GYM_LINE_BYTES }
    }
}
