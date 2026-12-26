// NEW: v0.4.0 FEATURES.md §6 — the doctor report's perf tail: the last 200 rows per head, and per
// provider the gateway keeps books for under a key no head has (BooksKeys), across both file generations,
// restricted to the 37 numeric perf keys (numbers only), model, outcome and account as safe tokens
// (a model id or label is operator-authored: prose there is omitted) and the compact / cache_cold flags
// as JSON booleans only. Split from
// DoctorReportTail.kt (concentration, 2026-09-13).
package splice.diagnostics.doctor.report

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.perf.LivenessProbe
import splice.core.perf.observation.PerfMetricRegistry
import splice.core.perf.observation.PerfProjection
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.util.HandledFailures
import splice.storage.config.StatePaths

private const val PERF_TAIL_ROWS = 200

/** Enough bytes for well over 200 rows per generation (a row is under 1 KiB); never a whole file. */
private const val PERF_TAIL_BYTES = 1 shl 20
private val JSON_NUMBER = Regex("^-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?$")
private const val ROWS = "rows"
private const val READ_ERROR = "read_error"
private val IDENTITY_FIELDS: Set<String> = setOf("model", "outcome", "account")

/** A key the report will read a file for: one path segment, no separators, no escaping. A provider's books sit under
 *  `providers.<key>` when a head of its name serves another provider. */
private val FILE_KEY = Regex("^(providers\\.)?[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
private const val UNSAFE_KEY = "this key is not a safe file name; its perf file was not read"
private val FLAG_FIELDS: Set<String> = setOf("compact", "cache_cold")
internal val perfNumericFields: Set<String> =
    (PerfMetricRegistry.schema(PerfProjection.SUPPORT)["metrics"] as JsonObject).keys

internal class DoctorReportPerf(
    private val statePaths: StatePaths,
    private val files: DoctorReportFiles,
    private val json: Json,
) {
    /** Per configured head, then per provider whose gateway turns no head's key holds: {rows: the last
     *  [PERF_TAIL_ROWS] rows, read_error when a file failed}. */
    fun perf(t: Topology?, names: SafeNames): JsonObject = buildJsonObject {
        t?.heads?.keys?.forEach { key -> put(names.head(key), perfRows(key, names)) }
        t?.let(::gatewayBooks)?.forEach { (key, provider) ->
            put(key.removeSuffix(provider) + names.provider(provider), perfRows(key, names))
        }
    }

    /** Each books key no head has, with the provider whose turns the gateway keeps under it. */
    private fun gatewayBooks(t: Topology): Map<String, String> =
        t.providers.keys.associateBy(BooksKeys(t)::forProvider).filterKeys { it !in t.heads }

    /** The reader path is constrained HERE, not by the alias the key prints under: a key that is
     *  not a plain file name never reaches the file system, whatever StatePaths would resolve. */
    private fun perfRows(key: String, names: SafeNames): JsonObject {
        val file = statePaths.perfStatsFile(key).normalize()
        val safe = FILE_KEY.matches(key) && file.startsWith(statePaths.stateDir.normalize())
        val read = if (safe) files.tails(file, PERF_TAIL_BYTES) else FileLines(emptyList(), UNSAFE_KEY)
        return buildJsonObject {
            put(
                ROWS,
                buildJsonArray {
                    read.lines.mapNotNull { line -> parsed(line) }
                        .filterNot(LivenessProbe::legacyRow)
                        .takeLast(PERF_TAIL_ROWS)
                        .forEach { row -> add(allowlisted(row, names)) }
                },
            )
            read.error?.let { put(READ_ERROR, it) }
        }
    }

    /** Same tolerant perf-tail reader as DoctorProbeWrite.perfRow: a malformed line is skipped, and read.error
     *  (set by the file source) is what carries a failed read. */
    private fun parsed(line: String): JsonObject? = try {
        json.parseToJsonElement(line).jsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("doctor_report_perf.parse_row", failure)
        null
    }

    /** Numeric keys keep only JSON numbers; model and outcome keep only safe TOKENS. Anything else a
     *  row carries — another key, a string where a number belongs, an array — is dropped. */
    private fun allowlisted(row: JsonObject, names: SafeNames): JsonObject = buildJsonObject {
        row.forEach { (key, value) ->
            when {
                key in perfNumericFields -> number(value)?.let { put(key, it) }
                key in IDENTITY_FIELDS -> string(value)?.let(names::token)?.let { put(key, it) }
                key in FLAG_FIELDS -> flag(value)?.let { put(key, it) }
            }
        }
    }

    /** A JSON number by the JSON grammar: NaN, Infinity and hex forms that Kotlin's parser tolerates
     *  are not numbers a consumer's parser accepts, so they are dropped, never re-emitted raw. */
    private fun number(value: JsonElement): JsonPrimitive? =
        (value as? JsonPrimitive)?.takeIf { !it.isString && JSON_NUMBER.matches(it.content) }
            ?.takeIf { it.content.toDoubleOrNull()?.isFinite() == true }

    private fun string(value: JsonElement): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A JSON boolean only: a string "true" is not a flag. */
    private fun flag(value: JsonElement): Boolean? =
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
}
