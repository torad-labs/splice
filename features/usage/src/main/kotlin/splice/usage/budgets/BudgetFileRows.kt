// The rows of a budgets.json edited by hand, read one at a time. A row splice can't enforce caps nothing by itself and
// is reported with what holds for its command now, and every other row stays in force. Of two rows for one command the
// first correct one counts.
package splice.usage.budgets

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.config.KnobWords
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.usage.ApiCostText

/** A row of the file that is not in force: the [command] it names (null when it names none), and the [reason], which
 *  starts with that name and says what holds now. */
public data class WrongBudgetRow(val command: String?, val reason: String)

/** The file's rows: the [budgets] in force, at most one per command, and the rows that are not. */
internal data class BudgetFileRows(val budgets: List<Budget>, val wrong: List<WrongBudgetRow>)

@Serializable
private data class BudgetRowsDocument(val budgets: List<JsonElement> = emptyList())

/** The row at [number], counted from 1: its [budget], or the [problem] that makes it none. */
private data class FileRow(val number: Int, val command: String?, val budget: Budget?, val problem: String?)

/** The row at [number] whose [budget] is in force. */
private data class RowInForce(val number: Int, val budget: Budget)

internal class BudgetRowReader(private val json: Json) {
    private val actions = KnobWords.BUDGET_ACTIONS.joinToString(" or ")

    /** The rows of [text], which throws when the document itself does not parse. */
    fun read(text: String): BudgetFileRows {
        val rows = json.decodeFromString(BudgetRowsDocument.serializer(), text).budgets
            .mapIndexed { index, row -> fileRow(index + 1, row) }
        val inForce = rows.mapNotNull { row -> row.budget?.let { RowInForce(row.number, it) } }
            .distinctBy { it.budget.head }
        val wrong = rows.filter { row -> inForce.none { it.number == row.number } }
            .map { row -> wrong(row, inForce.find { it.budget.head == row.command }) }
        return BudgetFileRows(inForce.map { it.budget }, wrong)
    }

    /** Why [budget] can't be enforced, or null when it can. The console prints it under the row it refused: UI words,
     *  one sentence, and never the head the row already names. */
    fun problem(budget: Budget): String? {
        val dailyUsd = budget.dailyUsd
        return when {
            budget.head.isBlank() -> "Every budget needs a head."
            budget.action !in KnobWords.BUDGET_ACTIONS -> "The action must be $actions, not '${budget.action}'."
            dailyUsd != null && dailyUsd < 0 -> "The daily cap can't be negative."
            else -> null
        }
    }

    private fun fileRow(number: Int, row: JsonElement): FileRow {
        val command = JsonScalars.str(row as? JsonObject, "head")?.takeIf { it.isNotBlank() }
        val budget = try {
            json.decodeFromJsonElement(Budget.serializer(), row)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("budget_file_rows.decode_row", failure)
            val shape = "A row needs a head, an action ($actions) and a daily_usd that is a number or null."
            return FileRow(number, command, null, shape)
        }
        val problem = problem(budget)
        return FileRow(number, command, budget.takeIf { problem == null }, problem)
    }

    /** [counts] is the row in force for the same command, if there is one. */
    private fun wrong(row: FileRow, counts: RowInForce?): WrongBudgetRow {
        val problem = row.problem ?: "Row ${row.number} is another budget for this command."
        val now = when {
            counts != null -> "Row ${counts.number} counts for it: ${described(counts.budget)}."
            row.command != null -> "This command has no cap until the row is fixed."
            else -> "It caps nothing until the row is fixed."
        }
        return WrongBudgetRow(row.command, "${row.command ?: "Row ${row.number}"}: $problem $now")
    }

    private fun described(budget: Budget): String =
        budget.dailyUsd?.let { "${budget.action} at ${ApiCostText.limit(it)} a day" } ?: "no daily cap"
}
