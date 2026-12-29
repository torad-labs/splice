package splice.usage.perf.query

import io.ktor.http.Parameters
import io.ktor.http.parseQueryString

internal object PerfLegacyParameters {
    fun problem(parameters: Parameters, operation: String): String? {
        val accepted = if (operation == "summary") setOf("window") else turns
        return when {
            parameters.names().any { it !in accepted } -> "selector_requires_contract_1"
            repeated(parameters) -> "duplicate_parameter"
            else -> parameters.getAll("ask").orEmpty().firstNotNullOfOrNull { nested(parseQueryString(it)) }
        }
    }

    private fun nested(ask: Parameters): String? = when {
        ask.names().any { it !in turns - "ask" } -> "nested_selector_requires_contract_1"
        ask.names().any { it in shared } -> "ask_shares_head_since_and_time_zone_of_the_request"
        repeated(ask) -> "duplicate_parameter"
        else -> null
    }

    private fun repeated(parameters: Parameters): Boolean =
        parameters.entries().any { it.key != "ask" && it.value.size != 1 }

    /** What every question of one request has in common, so one of them cannot set it for itself. */
    private val shared = setOf("head", "since", "time_zone")
    private val turns = setOf(
        "head", "since", "n", "from", "until", "model", "outcome", "session", "project", "account", "local", "compact",
        "silence_ms", "queued_ms", "resumed", "started_over", "test", "unattributed", "time_zone", "order", "usage",
        "peak", "ask",
    )
}
