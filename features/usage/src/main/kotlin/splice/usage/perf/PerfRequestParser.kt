// Query parsing and validation for GET /api/perf/turns, split out of PerfRoutes so request parsing stays pure and
// independent of Ktor response writing and window reduction.
package splice.usage.perf

import io.ktor.http.Parameters
import io.ktor.http.parseQueryString
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import java.time.DateTimeException
import java.time.ZoneId

// why: the row count an absent `?n=` asks for. It mirrors the tail bound /api/perf and /api/logs
// already apply, so no route in this family answers a different number of rows for one request.
private const val DEFAULT_TURNS = 200

// why: the ceiling the clamp holds `?n=` under, at the family's own MAX_TAIL. Clamped rather than
// refused, and the EFFECTIVE value is what the payload reports, so the clamp is never silent.
private const val MAX_TURNS = 2_000

/** Validated query parameters for GET /api/perf/turns, or the exact 400 refusal message. */
internal sealed class PerfTurnsAskResult {
    data class Parsed(val window: AskedWindow) : PerfTurnsAskResult()

    data class Refused(val message: String) : PerfTurnsAskResult()
}

/** Parses and validates `/api/perf/turns` query parameters against [clock]. */
internal class PerfRequestParser(
    private val clock: WallClock,
) {
    private val readFilter = TurnsFilterReader()

    /** The `since`/`n`/filter/timezone window this request asks for, or the exact refusal message. */
    fun parseTurns(params: Parameters, tags: ProjectTags): PerfTurnsAskResult {
        // A `since` that is not a number is REFUSED, never replaced by the default. Substituting 24h
        // for a request the caller spelled differently answers a question nobody asked while looking
        // exactly like an answer to the one that was — the class of defect this route's count/returned
        // fields exist to prevent, committed by the route itself. The family's `tail` helper does
        // substitute its default here; this route deliberately does not.
        val sinceText = params["since"]
        val since = if (sinceText == null) clock() - PerfWindow.H24.ms else sinceText.toLongOrNull()
        if (since == null || since < 0) {
            return PerfTurnsAskResult.Refused(
                "since must be a non-negative epoch-ms instant, got '$sinceText'",
            )
        }

        val zoneText = params["time_zone"] ?: "UTC"
        val zone = try {
            ZoneId.of(zoneText)
        } catch (failure: DateTimeException) {
            HandledFailures.record("perf_routes.parse_time_zone", failure)
            return PerfTurnsAskResult.Refused("unknown time_zone: $zoneText")
        }

        val asks = params.getAll("ask").orEmpty().map { askedOf(parseQueryString(it), since, zone, tags) }
        val asked = askedOf(params, since, zone, tags)
        val unread = (listOf(asked) + asks).firstOrNull { it.refusal != null }
        val window = asked.window?.copy(asks = asks.mapNotNull { it.window })
        return if (unread != null || window == null) {
            PerfTurnsAskResult.Refused(unread?.refusal.orEmpty())
        } else {
            PerfTurnsAskResult.Parsed(window)
        }
    }

    /** One question's window, or the sentence naming what it could not read. */
    private data class AskRead(val window: AskedWindow?, val refusal: String? = null)

    private fun askedOf(params: Parameters, since: Long, zone: ZoneId, tags: ProjectTags): AskRead {
        val nText = params["n"]
        val read = readFilter(params)
        val filter = (read as? TurnsFilterRead.Read)?.filter?.inProject(params["project"], tags)
        val orderText = params["order"]
        val order =
            if (orderText == null) TurnsOrder.NEWEST else TurnsOrder.entries.firstOrNull { it.wire == orderText }
        val window = rowsAsked(nText)?.let { n ->
            filter?.takeIf { order != null }?.let {
                val usage = params["usage"]
                val figures = AskedFigures(usage != "0", params["peak"] == "1", usage == "names")
                AskedWindow(since, AskedRows(n, order ?: TurnsOrder.NEWEST), it, zone, figures, tags = tags)
            }
        }
        return AskRead(window, refusal(nText, read, orderText, order).takeIf { window == null })
    }

    /** The rows `?n=` asks for, or null when it is not a whole number. Clamped rather than refused, and the
     *  EFFECTIVE n is what the payload reports: this is the family's own tail bound (/api/perf and /api/logs
     *  clamp identically), and a clamp the payload states is not the silent substitution an unparseable
     *  `since` would have been. */
    private fun rowsAsked(nText: String?): Int? =
        if (nText == null) DEFAULT_TURNS else nText.toIntOrNull()?.coerceIn(1, MAX_TURNS)

    /** Why a request whose `n` or filters could not be read is refused, naming the parameter. */
    private fun refusal(nText: String?, read: TurnsFilterRead, orderText: String?, order: TurnsOrder?): String =
        if (rowsAsked(nText) == null) {
            "n must be a whole number of rows, got '$nText'"
        } else if (order == null) {
            "order must be newest or price, got '$orderText'"
        } else {
            (read as? TurnsFilterRead.Refused)?.message.orEmpty()
        }
}
