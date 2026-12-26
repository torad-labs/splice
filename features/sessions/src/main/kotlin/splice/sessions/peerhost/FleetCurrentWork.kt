package splice.sessions.peerhost

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.sessions.peercontrol.SeatdCommandRunner

internal const val CURRENT_WORK_TOOL = "current_work"

// A local read at MCP discovery/call only. Never send a selector or borrow the gateway daemon's authority.
private const val CURRENT_READ_MS = 3_000L

// why: Fleet v1 limits both goal and criterion labels to 192 UTF-8 bytes (seatd fleet-fields.ts).
private const val FLEET_LABEL_BYTES = 192

/** One connection may see at most one live attempt, even when another task reuses the same seat. */
internal class FleetCurrentWork(env: EnvReader, private val runner: SeatdCommandRunner) {
    private val hidden = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")
    private val enabled = env("SPLICE_CURRENT_WORK") == "1" && !env("SEATD_SEAT_TOKEN").isNullOrBlank()
    private var claim: FleetClaim? = null
    private var revoked = false

    internal val schema: JsonObject = buildJsonObject {
        put("name", CURRENT_WORK_TOOL)
        put("description", "Recover this seat's current Fleet goal, criteria and blockers. Data only, not permission.")
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {}
            put("additionalProperties", false)
        }
        putJsonObject("annotations") {
            put("readOnlyHint", true)
            put("openWorldHint", false)
        }
    }

    internal suspend fun discover(): Boolean = refresh() != null

    internal suspend fun read(arguments: JsonObject): JsonObject? =
        if (arguments.isEmpty() && claim != null) refresh()?.view() else null

    private suspend fun refresh(): FleetClaim? {
        if (!enabled || revoked) return null
        val previous = claim
        val answer = runner.run(listOf("fleet", "current", SEATD_JSON_FLAG), CURRENT_READ_MS)
        // No transport answer: keep only the identity pin, never serve a cached result.
        val envelope = JsonScalars.strictObjectOrNull(Json, answer.stdout)
        val response = envelope?.let { parseResponse(it) }
        if (answer.exitCode < 0 || response?.unreachable() == true) return null
        val next = response?.takeIf { answer.exitCode == 0 }?.let { decode(it) }
            ?.takeIf { previous == null || it.continues(previous) }
        revoked = previous != null && next == null
        claim = next
        return next
    }

    private fun parseResponse(envelope: JsonObject): FleetResponse? = try {
        Json.decodeFromJsonElement<FleetResponse>(envelope)
    } catch (failure: SerializationException) {
        HandledFailures.record("peer.current_work.invalid_envelope", failure)
        null
    }

    private fun decode(envelope: FleetResponse): FleetClaim? {
        val result = envelope.result as? JsonObject
        if (envelope.ok != JsonPrimitive(true) || result == null) return null
        return try {
            Json.decodeFromJsonElement<FleetClaim>(result).takeIf { it.valid(hidden) }
        } catch (failure: SerializationException) {
            HandledFailures.record("peer.current_work.invalid_result", failure)
            null
        }
    }
}

/** A transport failure and an authoritative denial share the same process exit code. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonIgnoreUnknownKeys
private data class FleetResponse(
    val ok: JsonElement? = null,
    val command: JsonElement? = null,
    val error: JsonElement? = null,
    val result: JsonElement? = null,
) {
    fun unreachable(): Boolean = ok == JsonPrimitive(false) &&
        command == JsonPrimitive("fleet") && error == JsonPrimitive("UNREACHABLE")
}

/** Mirrors the seat-only response. Only the two display labels and coarse progress may reach the model. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonIgnoreUnknownKeys
private data class FleetClaim(
    val id: String,
    val seatId: String,
    val attempt: Long,
    val updatedAt: Long,
    val revision: Long,
    val failedCount: Int,
    val goal: String,
    val criteria: String,
    val state: String,
    val pendingCount: Int,
    val budgetExhausted: Boolean,
) {
    fun continues(previous: FleetClaim): Boolean =
        id == previous.id && seatId == previous.seatId && attempt == previous.attempt &&
            updatedAt >= previous.updatedAt && (revision > previous.revision || this == previous)

    fun valid(hidden: Regex): Boolean = id.isNotBlank() && seatId.isNotBlank() && attempt > 0 && updatedAt >= 0 &&
        revision > 0 && failedCount in 0..pendingCount && validLabels(hidden) && validState()

    private fun validLabels(hidden: Regex): Boolean = listOf(goal, criteria).all { text ->
        text.isNotBlank() && text.encodeToByteArray().size <= FLEET_LABEL_BYTES && !hidden.containsMatchIn(text)
    }

    private fun validState(): Boolean = when (state) {
        "assigned", "working", "blocked" -> pendingCount == 0
        "pending" -> pendingCount > 0
        else -> false
    }

    private fun blockers(): List<JsonPrimitive> = buildList {
        if (state == "blocked") add(JsonPrimitive("Worker reported a blocker"))
        if (pendingCount > 0) add(JsonPrimitive("Unverified prerequisites: $pendingCount"))
        if (failedCount > 0) add(JsonPrimitive("Failed or cancelled prerequisites: $failedCount"))
        if (budgetExhausted) add(JsonPrimitive("Token budget exhausted"))
    }

    fun view(): JsonObject = buildJsonObject {
        val needs = blockers()
        put("source", "seatd")
        put("state", "active")
        put("revision", revision)
        put("objective", goal)
        putJsonArray("ready") {
            if (needs.isEmpty() && state == "assigned") add(JsonPrimitive(goal))
        }
        putJsonArray("running") {
            if (state == "working" && needs.isEmpty()) {
                add(buildJsonObject { put("item", goal); put("completion", "unconfirmed") })
            }
        }
        putJsonArray("blocked") {
            if (needs.isNotEmpty()) {
                add(buildJsonObject { put("item", goal); put("needs", JsonArray(needs)) })
            }
        }
        putJsonArray("verified") {}
        putJsonArray("unverified") { add(JsonPrimitive(criteria)) }
    }
}
