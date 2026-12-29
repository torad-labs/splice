// PORT-OF: ControlServer.kt (ControlPayloads.perfJson) @ a77531a — invariants unchanged: the
// per-head stage aggregation (NEW bottleneck instrument), split out as the sole importer of
// splice.core.perf in the file.
package splice.usage.perf

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.perf.PerfKeys
import splice.core.perf.PerfRowWire
import splice.core.util.WallClock
import splice.core.wire.ControlFields.HEADS
import splice.core.wire.ControlFields.KEY
import splice.core.wire.ControlFields.LABEL
import splice.core.wire.ControlFields.PROVIDER
import splice.usage.UsageHeads
import splice.usage.perf.query.PerfQueryHttp

/** The read error of a head whose owner wired no perf row source: its summary says so, never "no turns". */
private const val UNWIRED_SUMMARY =
    "the daemon wired no perf row source for this head; /api/perf/summary cannot report its turns"

public class PerfPayloads(
    private val heads: UsageHeads,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {

    private val summary = PerfSummary(clock)

    /** `/api/perf/summary?window=1h|24h|7d` (v0.4.0, FEATURES.md §3): one summary per head. An absent
     *  window is 24h; an unknown one is refused with 400, never answered with a different window
     *  (the CLI refuses the same input). */
    public suspend fun summary(call: ApplicationCall) {
        if (PerfQueryHttp.refusedLegacy(call, "summary")) {
            return
        }
        val label = call.request.queryParameters["window"]
        val window = if (label == null) PerfWindow.H24 else summary.window(label)
        if (window == null) {
            call.respondText(
                buildJsonObject { put("error", "unknown window '$label'; use 1h, 24h or 7d") }.toString(),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
        } else {
            call.respondText(summaryJson(window), ContentType.Application.Json)
        }
    }

    internal fun summaryJson(window: PerfWindow): String {
        val now = clock()
        return buildJsonObject {
            putJsonArray(HEADS) {
                heads.all().forEach { m ->
                    val folded = foldHead(m.sinks.perfRows, window, now)
                    addJsonObject {
                        put(KEY, m.key)
                        put(PROVIDER, m.label)
                        folded.forEach { (k, v) -> put(k, v) }
                    }
                }
            }
        }.toString()
    }

    // why: a week of rows is hundreds of MB of file, and the full-row tier holds 16 MiB of it, so reading the summary's
    // window through window() decoded the rest again on every call (21 s warm). The compact tier the turns
    // route reads holds every row of the window, so the summary folds that and a second call reads nothing new.
    private fun foldHead(source: PerfRowsSource?, window: PerfWindow, now: Long): JsonObject {
        val since = now - window.ms
        return when (source) {
            null -> summary.json(PerfRowsWindow(emptyList(), readError = UNWIRED_SUMMARY), window, now)
            is ProjectedPerfRowsSource -> source.projected(since) { summary.json(it.window, window, now) }
            else -> summary.json(source.window(since), window, now)
        }
    }

    // {heads:[{key,label,count,stages:{<field>:{count,p50,p95,max}}}]} — fields are the TurnPerf
    // marks/counters (PerfKeys names), marks first in pipeline order, counters after.
    public fun perfJson(tailN: Int): String = buildJsonObject {
        put("window", tailN)
        putJsonArray(HEADS) {
            heads.all().forEach { m ->
                val rows = m.sinks.perf?.tailNumeric(tailN).orEmpty()
                addJsonObject {
                    put(KEY, m.key)
                    put(LABEL, m.label)
                    put(PROVIDER, m.label)
                    put("count", rows.size)
                    putJsonObject("stages") {
                        orderedPerfFields(rows).forEach { field ->
                            val values = rows.mapNotNull { it[field] }
                            summary.stats(values)?.let { put(field, it) }
                        }
                    }
                }
            }
        }
    }.toString()

    /** PerfKeys.markOrder first (pipeline order), then every other seen field alphabetically. */
    private fun orderedPerfFields(rows: List<Map<String, Long>>): List<String> {
        val seen = rows.flatMapTo(LinkedHashSet()) { it.keys } - PerfRowWire.TS
        val marks = PerfKeys.markOrder.filter { it in seen }
        val rest = (seen - PerfKeys.markOrder.toSet()).sorted()
        return marks + rest
    }
}
