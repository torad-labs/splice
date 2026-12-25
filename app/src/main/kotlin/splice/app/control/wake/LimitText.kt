package splice.app.control.wake

import splice.core.util.HandledFailures
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** A plan limit as a client wrote it into its conversation. */
internal data class LimitWords(val resetMs: Long?)

/** How the clients and splice's own lines name a plan limit. A burst rate limit or an unpaid balance is neither. */
private val PLAN_LIMIT = Regex(
    """\b((usage|weekly|session|\d+-hour|hit your( (?!spend)\w+)?) limit|quota reached)\b""",
    RegexOption.IGNORE_CASE,
)

/** A Gemini session that was already running when splice was updated still writes its limit as an ordinary reply, not
 *  as the error splice's own translator writes now. Goes with the release after this one. */
private val OLD_REPLY = Regex("""^\W*Individual quota reached\.""")

private val EPOCH = Regex("""limit reached\|(\d{10})\b""")
private val RELATIVE = Regex("""(?:resets?|try again) in ((?:\d+\s*[a-z]+[\s,]*(?:and )?)+)""", RegexOption.IGNORE_CASE)
private val SPAN = Regex("""(\d+)\s*(d|h|m|s)""", RegexOption.IGNORE_CASE)
private val CLOCK = Regex(
    """(?:resets?|until|try again)(?: at| on)? """ +
        """(?:([A-Z][a-z]{2})[a-z]* (\d{1,2})(?:,? at|,)? )?(\d{1,2})(?::(\d{2}))? ?([AaPp])[Mm]""",
)
private val ZONE = Regex("""\(([A-Za-z]+/[A-Za-z_/]+)\)""")

// why: an ordinary reply that merely discusses a limit is longer than the client's own one or two sentences.
private const val MAX_OLD_REPLY_CHARS = 400
private const val HALF_DAY = 12

/** The hour's place among the groups of [CLOCK], after the month and the day. */
private const val HOUR_GROUP = 3

/** Recognises the sentences a client ends a turn with at a plan limit, and the reset they name. */
internal class LimitText(private val zone: ZoneId = ZoneId.systemDefault()) {
    /** An ordinary assistant reply that is a limit and nothing else ([OLD_REPLY]). */
    fun reply(text: String, atMs: Long): LimitWords? =
        text.takeIf { it.length <= MAX_OLD_REPLY_CHARS && OLD_REPLY.containsMatchIn(it) }
            ?.let { LimitWords(reset(it, atMs)) }

    /** The text of an error record the client itself marked as one. */
    fun error(text: String, atMs: Long): LimitWords? =
        text.takeIf { PLAN_LIMIT.containsMatchIn(it) }?.let { LimitWords(reset(it, atMs)) }

    private fun reset(text: String, atMs: Long): Long? =
        EPOCH.find(text)?.let { TimeUnit.SECONDS.toMillis(it.groupValues[1].toLong()) }
            ?: RELATIVE.find(text)?.let { relative(it.groupValues[1], atMs) }
            ?: CLOCK.find(text)?.let { clock(it, text, atMs) }

    private fun relative(span: String, atMs: Long): Long = atMs + SPAN.findAll(span).sumOf { part ->
        val count = part.groupValues[1].toLong()
        when (part.groupValues[2].lowercase()) {
            "d" -> TimeUnit.DAYS.toMillis(count)
            "h" -> TimeUnit.HOURS.toMillis(count)
            "m" -> TimeUnit.MINUTES.toMillis(count)
            else -> TimeUnit.SECONDS.toMillis(count)
        }
    }

    /** A clock time with no day is the next one after the limit; a day already past is next year's. */
    private fun clock(match: MatchResult, text: String, atMs: Long): Long? = try {
        val at = Instant.ofEpochMilli(atMs).atZone(zoneOf(text))
        val day = day(match, at)
        val named = (day ?: at.toLocalDate()).atTime(time(match)).atZone(at.zone)
        val reset = when {
            day == null && !named.isAfter(at) -> named.plusDays(1)
            day != null && named.isBefore(at.minusDays(1)) -> named.plusYears(1)
            else -> named
        }
        reset.toInstant().toEpochMilli()
    } catch (failure: DateTimeException) {
        // a day, hour or zone no calendar has: the limit stands and its reset is unknown
        HandledFailures.record("session_wake.limit_reset", failure)
        null
    }

    private fun zoneOf(text: String): ZoneId = ZONE.find(text)?.let { ZoneId.of(it.groupValues[1]) } ?: zone

    private fun day(match: MatchResult, at: ZonedDateTime): LocalDate? {
        val (month, day) = match.groupValues.drop(1)
        val named = Month.entries.firstOrNull { month.isNotEmpty() && it.name.startsWith(month.uppercase()) }
        return named?.let { LocalDate.of(at.year, it, day.toInt()) }
    }

    private fun time(match: MatchResult): LocalTime {
        val (hour, minute, half) = match.groupValues.drop(HOUR_GROUP)
        val afternoon = if (half.lowercase() == "p") HALF_DAY else 0
        return LocalTime.of(hour.toInt() % HALF_DAY + afternoon, minute.ifEmpty { "0" }.toInt())
    }
}
