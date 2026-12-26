package splice.core.perf.observation

import kotlinx.serialization.Serializable

@Serializable
public enum class PerfProjection { LOCAL, SUPPORT, EXPORT }

@Serializable
public enum class PerfMetricType { COUNTER, HISTOGRAM, GAUGE, LEGACY }

@Serializable
public data class PerfMetricDefinition(
    public val id: String,
    public val description: String,
    public val type: PerfMetricType,
    public val unit: String,
    public val origin: String,
    public val end: String,
    public val population: String,
    public val events: Set<PerfEventKind> = emptySet(),
    public val projections: Set<PerfProjection> = PerfProjection.entries.toSet(),
    public val missingReasons: List<String> = listOf("not_observed", "unsupported_path", "collection_disabled"),
    public val paths: List<String> = listOf("streaming", "non_streaming", "local", "remote"),
)
