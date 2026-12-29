package splice.usage.perf

import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.perf.PerfKeys
import splice.usage.UsageHead
import splice.usage.UsageHeadSinks
import splice.usage.UsageHeadStatusline
import splice.usage.UsageHeadWarn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

/** What the /api/perf/turns and /api/perf/price tests share: the same tokens, accounts, rate cards and heads. */
internal object PerfFixtures {
    /** One billed request: 1,000 input tokens, 900 of them read from cache, 100 output, none written to cache. */
    val billedTokens: Map<String, Long> = mapOf(
        PerfKeys.IN_TOKENS to 1_000L,
        PerfKeys.CACHED_TOKENS to 900L,
        PerfKeys.OUT_TOKENS to 100L,
        PerfKeys.CACHE_WRITE_TOKENS to 0L,
    )

    /** The selected account `plan` on an active pro plan, and the account `key` with no plan. */
    val planAndKeyPool = HeadAccountPoolSource {
        HeadAccountPoolView(
            "plan",
            listOf(HeadAccountView("plan", true, true, true, "pro"), HeadAccountView("key", false, false, true, null)),
            null,
        )
    }

    /** `m` priced at 1 in, 0.1 cached and 4 out per million tokens, and `free` with no rates. */
    val pricedAndFree = ModelCatalog(
        discoveryPrefix = "synthetic--",
        models = listOf(
            ModelEntry("m", contextWindow = 100_000, rates = ModelRates(1.0, 0.1, 4.0)),
            ModelEntry("free", contextWindow = 100_000),
        ),
        defaultContextWindow = 100_000,
    )

    /** The head `synthetic` on the [pricedAndFree] card, answering each read with the [rows] at or after its cutoff. */
    fun syntheticHead(rows: List<PerfRow>, pool: HeadAccountPoolSource? = null): UsageHead = UsageHead(
        key = "synthetic",
        label = "Synthetic",
        usage = HeadUsageSource { UsageView(0, 0, null) },
        warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
        sinks = UsageHeadSinks(
            perfRows = PerfRowsSource { since -> PerfRowsWindow(rows.filter { it.ts >= since }) },
            accountPool = pool,
        ),
        statusline = UsageHeadStatusline(catalog = pricedAndFree),
    )

    /** The head `kimi` answering every read with all of [rows], its one model `m` priced at 1 in, 0.1 cached, 4 out. */
    fun kimiHead(rows: List<PerfRow>): UsageHead = UsageHead(
        key = "kimi",
        label = "claude-kimi",
        usage = HeadUsageSource { UsageView(0, 0, null) },
        warn = UsageHeadWarn(warnPct = 80, warnTokens5h = 0),
        sinks = UsageHeadSinks(perfRows = PerfRowsSource { PerfRowsWindow(rows) }),
        statusline = UsageHeadStatusline(
            catalog = ModelCatalog(
                discoveryPrefix = "claude-kimi--",
                models = listOf(
                    ModelEntry(
                        "m",
                        "M",
                        contextWindow = 256_000,
                        rates = ModelRates(input = 1.0, cacheRead = 0.1, output = 4.0),
                    ),
                ),
                defaultContextWindow = 256_000,
            ),
        ),
    )
}
