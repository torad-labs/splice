// One command under a block budget, its model on a rate card, over the perf rows a test gives it as the day's history.
package splice.usage.budgets

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import splice.core.config.KnobWords
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.util.WallClock
import splice.upstream.Ticker
import splice.usage.perf.PerfRow
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.PerfRowsWindow
import java.nio.file.Path
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
internal object SyntheticBudget {
    /** When the daemon started: 01:00 UTC, so the day has an hour of history before it. */
    const val BOOT = 20_000L * 86_400_000L + 3_600_000L
    const val HEAD = "synthetic"
    const val MODEL = "synthetic-priced"

    /** One dollar per million fresh input tokens, a tenth of that for a cache read, four for output. */
    val catalog = ModelCatalog(
        discoveryPrefix = "synthetic--",
        models = listOf(ModelEntry(MODEL, contextWindow = 200_000, rates = ModelRates(1.0, 0.1, 4.0))),
        defaultContextWindow = 200_000,
    )

    /** A new enforcement over a new store in [tmp] that blocks [HEAD] at [cap] dollars a day. */
    fun owner(tmp: Path, cap: Double, history: List<PerfRow> = emptyList()): BudgetEnforcement {
        val store = BudgetStore(tmp.resolve("budget.json"), {})
        store.replace(listOf(Budget(HEAD, cap, KnobWords.BUDGET_BLOCK)))
        val scope = TestScope()
        return BudgetEnforcement(
            store,
            BudgetAlert { _, _ -> },
            HeadPerfHistory { PerfRowsSource { PerfRowsWindow(history) } },
            {},
            WallClock { BOOT },
            BudgetSeedRuntime(scope, UnconfinedTestDispatcher(scope.testScheduler), Ticker { false }),
            ZoneOffset.UTC,
        )
    }
}
