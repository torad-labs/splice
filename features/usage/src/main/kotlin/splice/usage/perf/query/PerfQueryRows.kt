package splice.usage.perf.query

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.perf.OutcomeTag
import splice.core.util.JsonScalars
import splice.usage.perf.history.PerfCursorPage
import splice.usage.perf.history.PerfCursorQuery
import splice.usage.perf.history.PerfCursorRequest
import splice.usage.perf.history.PerfCursorSource
import splice.usage.perf.history.PerfRowPredicate
import splice.usage.perf.query.PerfQueryJson.envelope
import splice.usage.perf.query.PerfQueryJson.numeric
import splice.usage.perf.query.PerfQueryJson.queryError
import splice.usage.perf.query.PerfQueryJson.strings
import splice.usage.perf.query.PerfQueryJson.textValue

/** Each head is frozen before any output. Continuations contain only opaque source cursors. */
internal class PerfQueryRows(private val sources: PerfQuerySources) {
    fun read(query: PerfQuery, filter: PerfQueryFilter, cursor: String?, pageSize: Int): JsonObject {
        val heads = sources.heads().filter { query.filters["head"]?.let { asked -> it == asked } != false }.sorted()
        val problem = headProblem(heads)
        if (problem != null) return problem
        val tokens = cursor?.let { PerfMultiCursor.decode(it, query, heads) }
        if (cursor != null && tokens == null) return queryError("invalid_cursor", "cursor_query_changed_or_malformed")
        val frozen = freeze(query, filter, heads, tokens)
        val failed = frozen.heads.values.firstOrNull { it.start == null }
        return if (failed != null) {
            result(query, frozen, emptyList(), emptyList(), null)
        } else {
            page(query, filter, frozen, pageSize)
        }
    }

    private fun headProblem(heads: List<String>): JsonObject? = when {
        heads.size > MAX_QUERY_HEADS -> queryError("head_limit", "too_many_heads", "unsupported")
        heads.any { sources.rows(it) !is PerfCursorSource } ->
            queryError("cursor_unavailable", "complete_legacy_row_export_requires_cursor_source", "unsupported")
        else -> null
    }

    private fun freeze(
        query: PerfQuery,
        filter: PerfQueryFilter,
        heads: List<String>,
        tokens: FrozenHeads?,
    ): FrozenHeads {
        val states = heads.associateWith { head ->
            val source = sources.rows(head) as? PerfCursorSource
                ?: return@associateWith HeadCursor(null, null, queryError("cursor_unavailable", "source_changed"))
            val old = tokens?.heads?.get(head)
            val owner: PerfCursorPage = source.page(request(query, filter, head, old?.start, 1))
            owner.use { page ->
                HeadCursor(
                    JsonScalars.str(page.metadata, "start_cursor"),
                    if (old != null) old.next else JsonScalars.str(page.metadata, "start_cursor"),
                    copyMetadata(page.metadata),
                )
            }
        }
        return FrozenHeads(states, if (tokens == null) filter.accountUnavailable(heads) else tokens.accountIssue)
    }

    private fun page(
        query: PerfQuery,
        filter: PerfQueryFilter,
        frozen: FrozenHeads,
        size: Int,
    ): JsonObject {
        val rows = ArrayList<JsonObject>()
        val ids = ArrayList<String>()
        val next = frozen.heads.toMutableMap()
        for ((head, state) in frozen.heads) {
            if (rows.size >= size || state.next == null) continue
            val source = sources.rows(head) as? PerfCursorSource
                ?: return queryError("cursor_unavailable", "source_changed")
            val owner: PerfCursorPage = source.page(request(query, filter, head, state.next, size - rows.size))
            owner.use { page ->
                if (JsonScalars.str(page.metadata, "snapshot_id") == null) {
                    next[head] = state.copy(metadata = copyMetadata(page.metadata))
                    return result(query, frozen.copy(heads = next), rows, ids, null)
                }
                rows.addAll(page.rows.map { PerfLegacyRows.render(head, it) })
                ids.addAll(page.recordIds.map { "$head:$it" })
                next[head] = state.copy(next = page.nextCursor, metadata = copyMetadata(page.metadata))
            }
        }
        val reached = frozen.copy(heads = next)
        val token = if (next.values.any { it.next != null }) PerfMultiCursor.encode(query, reached) else null
        return result(query, reached, rows, ids, token)
    }

    private fun copyMetadata(value: JsonObject): JsonObject =
        requireNotNull(JsonScalars.objectOrNull(Json, value.toString()))

    private fun request(
        query: PerfQuery,
        filter: PerfQueryFilter,
        head: String,
        cursor: String?,
        size: Int,
    ): PerfCursorRequest =
        PerfCursorRequest(
            PerfCursorQuery(query.fromMs, query.untilMs, PerfMultiCursor.hash(query)),
            PerfRowPredicate { filter.row(head, it) },
            cursor,
            size,
        )

    private fun result(
        query: PerfQuery,
        frozen: FrozenHeads,
        rows: List<JsonObject>,
        ids: List<String>,
        next: String?,
    ): JsonObject {
        val heads = frozen.heads
        val statuses = heads.values.map { JsonScalars.str(it.metadata, "status") }
        val total = heads.values.map { JsonScalars.str(it.metadata, "total_matching")?.toLongOrNull() }
        val traversed = statuses.all { it == "complete" }
        val complete = traversed && frozen.accountIssue == null
        val data = QueryData(query)
        data.complete = complete
        data.asOf = heads.values.mapNotNull {
            JsonScalars.str(it.metadata, "as_of_ms")?.toLongOrNull()
        }.minOrNull() ?: query.untilMs
        data.truncated = !traversed
        data.counts = buildJsonObject { put("record_unit", "legacy_row"); put("population_complete", complete) }
        if (!traversed) data.issue(incompleteIssue(heads, statuses), "rows")
        frozen.accountIssue?.let { data.issue(it, "accounts") }
        return envelope(
            query,
            data,
            buildJsonObject {
                put("status", status(data, total.filterNotNull().sum()))
                put("record_unit", "legacy_row")
                put("rows", JsonArray(rows))
                put("record_ids", strings(ids))
                put("next_cursor", textValue(next))
                put("total_matching", numeric(if (total.all { it != null }) total.filterNotNull().sum() else null))
                put("snapshot_id", JsonObject(heads.mapValues { it.value.metadata["snapshot_id"] ?: JsonNull }))
                put("heads", JsonObject(heads.mapValues { it.value.metadata }))
                put("export_complete", complete && next == null)
                put("order", "head_then_committed_source_order")
            },
        )
    }

    private fun status(data: QueryData, matching: Long): String = when {
        !data.complete -> data.status()
        matching == 0L -> "empty"
        else -> OutcomeTag.OK.wire
    }

    private fun incompleteIssue(heads: Map<String, HeadCursor>, statuses: List<String?>): String =
        heads.values.asSequence()
            .mapNotNull { state ->
                (state.metadata["read_errors"] as? JsonArray)
                    ?.firstNotNullOfOrNull { value ->
                        (value as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.content
                            ?.takeIf { it in CURSOR_READ_ISSUES }
                    }
            }
            .firstOrNull()
            ?: if ("busy" in statuses) "cursor_busy" else "cursor_incomplete"
}

internal data class HeadCursor(val start: String?, val next: String?, val metadata: JsonObject = JsonObject(emptyMap()))

/** One export's population as its first page chose it. [accountIssue] says why an account filter matched recorded
 *  values alone; the later pages read the same rows, so it stands for them too. */
internal data class FrozenHeads(val heads: Map<String, HeadCursor>, val accountIssue: String?)

// Freeze at most sixty-four head cursors so a multi-head traversal has bounded metadata and response state.
private const val MAX_QUERY_HEADS = 64

// Read errors are persisted metadata; expose only the closed cursor refusal vocabulary.
private val CURSOR_READ_ISSUES = setOf(
    "cursor_busy",
    "cursor_dedup_limit",
    "cursor_dedup_read_error",
    "cursor_directory_permissions",
    "cursor_disk_limit",
    "cursor_filter_changed",
    "cursor_index_changed",
    "cursor_index_invalid",
    "cursor_index_limit",
    "cursor_index_shortened",
    "cursor_inventory_limit",
    "cursor_manifest_limit",
    "cursor_offset_invalid",
    "cursor_record_changed",
    "cursor_record_malformed",
    "cursor_record_missing",
    "cursor_segment_changed",
    "cursor_segment_expired",
    "cursor_segment_limit",
    "cursor_segment_not_regular",
    "cursor_segment_shortened",
    "cursor_snapshot_expired",
    "cursor_work_limit",
)
