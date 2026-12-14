// NEW: the cache log line, split from TurnTelemetry (concentration, 2026-08-19) so the
// observability file is not billed for the usage subsystem.
package splice.head.usage

import splice.core.perf.PerfKeys

internal class TurnCacheLine(
    private val headKey: String,
) {
    /**
     * The cache line of a turn, formatted directly from the billed [counters] its perf row carries, so the log and
     * the row never disagree. [PerfKeys.IN_TOKENS] is total billed input (distinct from the uncached client input
     * bucket in [UsageHud]). Null for a row that billed no input: a step answered without asking the provider, or a
     * turn whose provider reported no usage.
     */
    fun rowLine(model: String, counters: Map<String, Long>, compact: Boolean): String? {
        val input = counters[PerfKeys.IN_TOKENS]?.takeIf { it > 0L } ?: return null
        val cached = counters[PerfKeys.CACHED_TOKENS] ?: 0L
        val output = counters[PerfKeys.OUT_TOKENS] ?: 0L
        val pct = (cached.toDouble() / input * FULL_PCT).toInt()
        val compactSuffix = if (compact) " compact" else ""
        return "[$headKey] cache: input=$input cached=$cached hit=$pct% " +
            "output=$output$compactSuffix model=$model\n"
    }
}
