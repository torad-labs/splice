package splice.diagnostics.testing

import kotlinx.serialization.json.JsonElement
import splice.core.budget.BudgetAmounts
import splice.diagnostics.playground.PlaygroundBlocked
import splice.diagnostics.playground.PlaygroundFailure
import splice.diagnostics.playground.PlaygroundOutcome
import splice.diagnostics.playground.PlaygroundResult
import splice.diagnostics.probe.PlaygroundTurn

/** The request body to compare against the provider's recorded wire. */
object PlaygroundFixture {
    fun of(model: String, prompt: String): String = PlaygroundTurn.of(model, prompt)

    data class Reply(val request: JsonElement, val response: JsonElement)

    data class Failure(val message: String, val kind: String?)

    fun sent(outcome: PlaygroundOutcome): Boolean = outcome is PlaygroundResult

    fun reply(outcome: PlaygroundOutcome): Reply {
        require(outcome is PlaygroundResult) { "Expected a playground result, got $outcome" }
        return Reply(outcome.request, outcome.response)
    }

    fun failure(outcome: PlaygroundOutcome): Failure {
        require(outcome is PlaygroundFailure) { "Expected a playground failure, got $outcome" }
        return Failure(outcome.message, outcome.kind?.wire)
    }

    fun rejected(message: String): PlaygroundOutcome = PlaygroundFailure(message)

    fun echoed(request: JsonElement, response: JsonElement): PlaygroundOutcome = PlaygroundResult(request, response)

    fun blocked(head: String, message: String, amounts: BudgetAmounts): PlaygroundOutcome =
        PlaygroundBlocked(head, message, amounts)
}
