// NEW: server mode (docs/specs/server-mode.md, F5, person-budgets). The budgets the operator set with `splice server
// budget set`: a daily and a monthly limit in USD for one person or for a team, and whether reaching one blocks that
// person's or that team's next turn or only reads over. Kept in `<state>/server/budgets.json` and read at each turn.
package splice.server.budget

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.config.KnobWords
import splice.storage.io.FileStateFile
import java.nio.file.Path

/** One budget: whose it is ([scope] and [name]), its limits (null: none that long), and its [action]. */
@Serializable
internal data class BudgetSetting(
    val scope: String,
    val name: String,
    @SerialName("daily_usd") val dailyUsd: Double? = null,
    @SerialName("monthly_usd") val monthlyUsd: Double? = null,
    val action: String = KnobWords.BUDGET_BLOCK,
)

/** What a request asks of one limit: to keep the one set ([keeps]), or to set [value] USD (null: none). */
internal data class LimitAsk(val keeps: Boolean, val value: Double? = null) {
    /** The limit this leaves of the one a budget [had]. */
    fun over(had: Double?): Double? = if (keeps) had else value
}

/** A change to the budget of [name] in [scope]: each limit, and the action (null: the one it has). */
internal data class BudgetPatch(
    val scope: String,
    val name: String,
    val daily: LimitAsk,
    val monthly: LimitAsk,
    val action: String?,
) {
    /** The budget this leaves of the one that [was] set: one with no limit when it leaves none. */
    fun over(was: BudgetSetting?): BudgetSetting = BudgetSetting(
        scope,
        name,
        daily.over(was?.dailyUsd),
        monthly.over(was?.monthlyUsd),
        action ?: was?.action ?: KnobWords.BUDGET_BLOCK,
    )
}

/** What a [BudgetPatch] came to. */
internal sealed class BudgetChange {
    data class Saved(val setting: BudgetSetting) : BudgetChange()

    /** The patch left [setting] no limit, so it is set no more. */
    data class Removed(val setting: BudgetSetting) : BudgetChange()

    /** The patch names no limit and none was set. */
    data object Unset : BudgetChange()

    /** The action is neither block nor warn. */
    data object BadAction : BudgetChange()

    /** This worker has retired and writes no more. */
    data object Retired : BudgetChange()
}

@Serializable
internal data class BudgetsFile(val budgets: List<BudgetSetting> = emptyList())

internal class BudgetBook(
    /** `<state>/server/budgets.json`. Read here, once; a file that is there and cannot be read throws. */
    file: Path,
    private val io: CoroutineDispatcher,
) {
    private val store = FileStateFile(file, BudgetsFile.serializer())
    private val mutation = Mutex()
    private var sealed = false

    @Volatile
    private var budgets: List<BudgetSetting> = store.read()?.budgets.orEmpty()

    /** Every budget, in the order they were first set. */
    fun all(): List<BudgetSetting> = budgets

    /** The budget of [name] in [scope], or null when none is set. */
    fun of(scope: SpendScope, name: String): BudgetSetting? =
        budgets.firstOrNull { it.scope == scope.wire && it.name == name }

    suspend fun sealForHandover() = mutation.withLock { sealed = true }

    /** Changes the budget [patch] names against what is set as the change is written, so two changes that each name
     *  another limit of one budget both land. */
    suspend fun change(patch: BudgetPatch): BudgetChange = mutation.withLock {
        val was = budgets.firstOrNull { it.scope == patch.scope && it.name == patch.name }
        val setting = patch.over(was)
        when {
            setting.dailyUsd == null && setting.monthlyUsd == null -> remove(was)
            setting.action !in budgetActions -> BudgetChange.BadAction
            was == null -> written(budgets + setting, BudgetChange.Saved(setting))
            else -> written(budgets.map { if (same(it, was)) setting else it }, BudgetChange.Saved(setting))
        }
    }

    private suspend fun remove(was: BudgetSetting?): BudgetChange =
        if (was == null) BudgetChange.Unset else written(budgets.filterNot { same(it, was) }, BudgetChange.Removed(was))

    /** [done], once [next] is written as every budget; this worker has retired when it is not. Under [mutation]. */
    private suspend fun written(next: List<BudgetSetting>, done: BudgetChange): BudgetChange {
        if (sealed) return BudgetChange.Retired
        withContext(io) { store.write(BudgetsFile(next)) }
        budgets = next
        return done
    }

    private fun same(a: BudgetSetting, b: BudgetSetting): Boolean = a.scope == b.scope && a.name == b.name
}

private val budgetActions = setOf(KnobWords.BUDGET_BLOCK, KnobWords.BUDGET_WARN)
