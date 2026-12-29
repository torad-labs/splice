package splice.usage.perf.query

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.util.Base64

internal object PerfObservationCursor {
    fun encode(cursor: FrozenObservations, query: PerfQuery): String {
        val token = buildJsonObject {
            put("cursor", cursor.source)
            put("account_issue", PerfQueryJson.textValue(cursor.accountIssue))
            put("query_hash", PerfMultiCursor.hash(query))
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token.toString().toByteArray(Charsets.UTF_8))
    }

    fun decode(cursor: String, query: PerfQuery): FrozenObservations? {
        if (cursor.length > MAX_CURSOR_CHARS) return null
        return try {
            val decoded = Base64.getUrlDecoder().decode(cursor).toString(Charsets.UTF_8)
            val value = JsonScalars.objectOrNull(Json, decoded)
            JsonScalars.str(value, "cursor")
                ?.takeIf { JsonScalars.str(value, "query_hash") == PerfMultiCursor.hash(query) }
                ?.let { FrozenObservations(it, JsonScalars.str(value, "account_issue")) }
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("perf_observation_cursor.decode", failure)
            null
        }
    }
}

/** Where one export continues in its [source], and why its account filter matched recorded values alone, if it did. */
internal data class FrozenObservations(val source: String, val accountIssue: String?)
