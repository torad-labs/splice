package splice.observability.export

import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfMetricRegistry

internal data class PrometheusRender(val text: String, val omitted: Int)

/**
 * Renders every series that fits under [PerfScrapeLimits.MAX_SCRAPE_TEXT_BYTES] and leaves the rest out whole.
 *
 * Until Dec 16, 2026 one byte over the cap refused the whole scrape. The series caps never bounded bytes: each histogram
 * series is 27 lines carrying its labels, so a daemon with enough heads, models and outcomes rendered more than
 * 256 KiB, and from 18:13 that day every scrape answered 503. Now gauges and counters, one line each, are admitted
 * first, then histograms with the most observations; whatever still does not fit is left out and reported in
 * `splice_export_omitted_series`. A series is never cut, so every sample present is exact.
 */
internal object PrometheusText {
    fun render(points: List<PerfAggregatePoint>, dropped: Long): PrometheusRender? {
        // Family order, so each family's samples stay together under its one TYPE line.
        val all = points.filter { it.metric in ExportSchema.metrics }.groupBy { it.metric }.values.flatten()
        val measure = StringBuilder()
        val sizes = IntArray(all.size) { i ->
            measure.setLength(0)
            series(measure, all[i])
            measure.length
        }
        val admitted = BooleanArray(all.size)
        val headed = HashSet<String>()
        var remaining = PerfScrapeLimits.MAX_SCRAPE_TEXT_BYTES - TRAILER_BYTES
        all.indices.sortedWith(compareBy({ isHistogram(all[it]) }, { -all[it].count })).forEach { i ->
            val metric = all[i].metric
            val cost = sizes[i] + if (metric in headed) 0 else header(metric).length
            if (cost <= remaining) {
                remaining -= cost
                admitted[i] = true
                headed += metric
            }
        }
        val omitted = admitted.count { !it }
        val out = PrometheusBuffer()
        var family: String? = null
        all.indices.filter { admitted[it] }.forEach { i ->
            if (all[i].metric != family) {
                family = all[i].metric
                out.append(header(all[i].metric))
            }
            series(out, all[i])
        }
        out.append("# TYPE splice_export_dropped_total counter\nsplice_export_dropped_total ")
            .append(dropped.toString()).append("\n")
        out.append("# TYPE splice_export_omitted_series gauge\nsplice_export_omitted_series ")
            .append(omitted.toString()).append("\n")
        return out.text()?.let { PrometheusRender(it, omitted) }
    }

    private fun isHistogram(point: PerfAggregatePoint): Boolean =
        ExportSchema.metrics.getValue(point.metric).type == "histogram"

    private fun header(id: String): String {
        val metric = ExportSchema.metrics.getValue(id)
        return "# TYPE ${name(id)} ${metric.type}\n"
    }

    private fun name(id: String): String {
        val metric = ExportSchema.metrics.getValue(id)
        return metric.name + if (metric.type == "counter") "_total" else ""
    }

    private fun series(out: Appendable, point: PerfAggregatePoint) {
        val metric = ExportSchema.metrics.getValue(point.metric)
        val name = name(point.metric)
        val labels = ExportSchema.attributes(ExportSchema.scope(point.scope)).asMap().entries.joinToString(",") {
            "${it.key.key}=\"${it.value}\""
        }
        when (metric.type) {
            "histogram" -> histogram(out, name, labels, point, metric.factor)
            "gauge" -> sample(out, name, labels, point.last?.times(metric.factor))
            else -> sample(out, name, labels, point.sum * metric.factor)
        }
    }

    private fun histogram(out: Appendable, name: String, labels: String, point: PerfAggregatePoint, factor: Double) {
        val bounds = PerfMetricRegistry.durationBoundsMs()
        var cumulative = 0L
        point.buckets.forEachIndexed { i, count ->
            cumulative += count
            val bound = bounds.getOrNull(i)?.times(factor)?.toString() ?: "+Inf"
            sample(out, "${name}_bucket", "$labels,le=\"$bound\"", cumulative.toDouble())
        }
        sample(out, "${name}_sum", labels, point.sum * factor)
        sample(out, "${name}_count", labels, point.count.toDouble())
    }

    private fun sample(out: Appendable, name: String, labels: String, value: Double?) {
        if (value == null || !value.isFinite()) return
        out.append(name).append('{').append(labels).append("} ").append(value.toString()).append('\n')
    }
}

// Keep room for the two export trailer families, whose counts may grow to 19 digits each.
private const val TRAILER_BYTES = 256
