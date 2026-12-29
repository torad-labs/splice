// The one command the perf tests read a log through, whatever source they give it.
package splice.usage.sources

import splice.usage.UsageHead
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadWarn
import splice.usage.perf.PerfRowsSource
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

internal fun syntheticHead(source: PerfRowsSource) = UsageHead(
    "synthetic",
    "claude-synthetic",
    HeadUsageSource { UsageView(0, 0, null) },
    warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
    sinks = UsageHeadSinks(perfRows = source),
)
