package splice.observability.export

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfScope

internal data class ExportSeries(val metric: String, val scope: PerfScope)

/** Projects the source's cumulative totals onto export labels. No state survives between samples. */
internal object ExportPoints {
    fun of(points: List<PerfAggregatePoint>): List<PerfAggregatePoint> {
        val series = LinkedHashMap<ExportSeries, PerfAggregatePoint>()
        points.filter(::exported).forEach { raw ->
            val point = raw.copy(scope = ExportSchema.scope(raw.scope))
            val key = ExportSeries(point.metric, point.scope)
            series[key] = series[key]?.let { combine(it, point) } ?: point
        }
        return series.values.toList()
    }

    /** Registered, not legacy, and observed at least once; a gauge is exported from its first reading. */
    private fun exported(point: PerfAggregatePoint): Boolean {
        val type = ExportSchema.metrics[point.metric]?.type ?: return false
        return type == "gauge" || (type != "legacy" && point.count > 0)
    }

    /** Two source scopes can project to one export series when a label is not exportable. */
    private fun combine(previous: PerfAggregatePoint, point: PerfAggregatePoint): PerfAggregatePoint =
        if (ExportSchema.metrics.getValue(point.metric).type != "gauge") {
            ExportPopulation.merge(previous, point)
        } else if (point.fromMs >= previous.fromMs) {
            point
        } else {
            previous
        }
}
