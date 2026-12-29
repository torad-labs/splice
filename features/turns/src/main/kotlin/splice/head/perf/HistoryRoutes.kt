// NEW: Oct 10, 2026 — the wire under Settings > Your data's history row: what splice holds, what a
// shorter window would delete, and the save that deletes exactly that.
//
// THREE CALLS, AND THE RULE THAT TIES THEM TOGETHER.
//  · GET /api/history — the saved window, what is held (turns, bytes, the oldest moment), the days
//    the bar is drawn from, and the rate the row reads as "About N MB a month".
//  · GET /api/history?days=N — the same, with `window` describing the window the person is NOW
//    CHOOSING, plus `cut`: what picking it would delete.
//  · PUT /api/history {days, delete_before_epoch_ms} — saves N and deletes exactly the records
//    before the moment that was on the screen. It answers only a store it could not trim (`not_deleted`):
//    the console reads the history again to redraw.
//
// THE MOMENT IS THE CONTRACT. `delete_before_epoch_ms` is not advice, it is the promise the person
// said yes to: the number under "Delete N turns" was counted at that moment, so the deletion is made
// at that moment and not at whatever the window works out to by the time the save arrives. A moment
// NEWER than the window now warrants is refused, because it would delete more than was shown; an
// older one is honoured and simply deletes less, which the background sweep tidies at its own pace.
// Every moment this wire hands out, and every moment it accepts, is on the hour
// (HistoryWindow.onTheHour): the hourly rollup can only be cut there, and a cut finer than that
// leaves a bucket whose records are half gone. It is also wide enough that the seconds a person
// spends reading the confirmation cannot move it. The tally counts at the minute, so an hour
// boundary is exact for it: no record is ever half counted.
//
// A PARTIAL READING NEVER AUTHORIZES A DELETION. If any record file could not be read whole, the
// count is not the whole count, so a save that carries a moment is refused outright with the reason
// and nothing is saved and nothing is deleted. The row reads "Not saved", which is true.
//
// SHORTENED TWICE BEFORE THE FIRST SWEEP SETTLES: nothing is remembered between calls.
// The prune finishes on the file lane before the PUT answers, and the next read rescans every file
// whose size or modified time moved, so the second cut is counted from what the first one left.
package splice.head.perf

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.json.SpliceJson
import splice.core.perf.HistoryWindow
import splice.core.perf.HistoryWindowWords
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.http.JsonReply
import splice.storage.config.StatePaths
import java.time.ZoneId
import kotlin.time.Duration.Companion.days

// why: a week of writing is enough to say what a month of it costs in disk, and short enough to
// answer for how the person works now rather than how they worked a month ago.
private const val RATE_WINDOW_DAYS = 7L

// why: the rate is quoted a month at a time, and a month is 30 days for this purpose.
private const val RATE_MONTH_DAYS = 30L

private const val BYTES = "bytes"

// why: one sentence for a reading that is not whole, said by the figure that is partial and by the
// refusal that will not delete on it, so a person reads the same cause in both places.
private const val NOT_WHOLE = "the records did not read whole: "

// why: the one refusal for a window that is neither a count of days nor the word forever, naming
// the setting and quoting what it got. The console's picker and its Custom field can only send whole
// days or `forever`, so this is read by someone editing splice.toml or the env var in a terminal,
// and the person fixing the file needs to see what they wrote.
private const val NOT_A_WINDOW = "historyRetentionDays takes a number of days or forever, not"

private const val MOMENT = "delete_before_epoch_ms"

// why: said to whoever wrote the save by hand, because the console sends back a moment it was handed.
private const val NOT_A_MOMENT = "$MOMENT takes a time in epoch milliseconds, not"

// why: the same refusal TurnKeptRoutes gives for the same cause, so one unwired install reads the
// same way on both rows of Your data.
private const val NOT_WIRED = "turn statistics paths are not wired"

/** Where a chosen window is persisted. Returns null when it was saved, or why it was refused. */
public fun interface HistoryWindowStore {
    public fun save(text: String): String?
}

/**
 * Everything else the one window covers, trimmed to the same moment the records were cut at: the
 * hourly spending totals, and finished sessions' own totals.
 *
 * When a person says yes to "Delete 25,877 turns", everything history covers
 * is gone at that moment. Someone who chose "Today only" for privacy and still saw last week's
 * spending on Usage would have been told something false, and no sentence on the page covers that.
 * Returns the first reason a store could not be trimmed, so a save that did not do all of what it
 * said says so, or null when it did.
 */
public fun interface HistoryStores {
    public fun trimBefore(momentMs: Long): String?
}

/** The history row's reads and its one save. */
public class HistoryRoutes(
    private val paths: StatePaths?,
    private val saved: HistoryWindowStore,
    /** The other stores the window covers. Trimmed at the same moment, in the same save. */
    private val others: HistoryStores = HistoryStores { null },
    private val clock: WallClock = WallClock { System.currentTimeMillis() },
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val log: LogSink = LogSink(DaemonLog::write),
    /** Held by the caller across calls, because its scan cache is the whole reason a page poll is
     *  cheap; these routes themselves are built per request, like every other console port. */
    private val inventory: HistoryDays = HistoryDays(zone),
) {
    private val json = SpliceJson.ignoreUnknown

    /** What splice holds under [window], and what [proposedDays] would delete when it is given. */
    public fun read(window: HistoryWindow, proposedDays: String? = null): JsonReply {
        val source = paths ?: return refuse(HttpStatusCode.ServiceUnavailable, NOT_WIRED)
        val proposed = proposedDays?.let { HistoryWindowWords.of(it, zone) }
        if (proposedDays != null && proposed == null) return notAWindow(proposedDays)
        return Cancellables.runCatchingCancellable {
            val held = inventory.held(source.stateDir, source.perfArchiveDir)
            val cut = proposed?.let { pick -> cutoff(pick)?.let(held::before) }
            body(proposed ?: window, held, cut)
        }.fold(
            onSuccess = { JsonReply(HttpStatusCode.OK, it) },
            onFailure = {
                refuse(HttpStatusCode.InternalServerError, "cannot read the history: ${SafeFailureText.render(it)}")
            },
        )
    }

    /** Save the window in [request] and delete exactly the records it showed the person. */
    public fun save(request: String): JsonReply {
        val source = paths ?: return refuse(HttpStatusCode.ServiceUnavailable, NOT_WIRED)
        val asked = asked(request)
        if (asked.window == null) return notAWindow(asked.word)
        if (asked.badMoment != null) return refuse(HttpStatusCode.BadRequest, "$NOT_A_MOMENT ${asked.badMoment}")
        val window = asked.window
        return Cancellables.runCatchingCancellable { apply(window, asked.deleteBefore, source) }.fold(
            onSuccess = { it },
            onFailure = {
                refuse(HttpStatusCode.InternalServerError, "cannot save the window: ${SafeFailureText.render(it)}")
            },
        )
    }

    private fun apply(window: HistoryWindow, asked: Long?, source: StatePaths): JsonReply {
        val held = inventory.held(source.stateDir, source.perfArchiveDir)
        // On the hour, whatever arrived. The console echoes back the moment a read handed it, which
        // is already on the hour, so this binds only a hand-written PUT: a cut inside an hour would
        // take part of an hourly bucket's records and leave the bucket (HistoryWindow.onTheHour).
        val moment = asked?.let(window::onTheHour)
        // The save is attempted only once the moment is allowed, so a refusal leaves both the window
        // and the records exactly as they were and the row reads "Not saved" truthfully.
        val refused = refusal(window, held, moment)
            ?: saved.save(window.text)?.let { refuse(HttpStatusCode.BadRequest, "not saved: $it") }
        if (refused != null) return refused
        val missed = moment?.let { cut(it, source) }
        // The console redraws from a fresh read, so the save answers only what it could not do.
        return JsonReply(HttpStatusCode.OK, JsonWire.string(buildJsonObject { missed?.let { put("not_deleted", it) } }))
    }

    /**
     * Cuts the records and everything else history covers at ONE moment, the one the person was shown, and answers what
     * is still there, or null when all of it went. The window is saved by now, so records that could not be deleted are
     * named beside that save. They are no failed save, and they keep no other store from its cut.
     */
    private fun cut(moment: Long, source: StatePaths): String? {
        val records = Cancellables.runCatchingCancellable {
            HistoryPrune(log).before(moment, source.stateDir, source.perfArchiveDir)
        }.exceptionOrNull()?.let { "the turn records: ${SafeFailureText.render(it)}" }
        if (records != null) log("[history] the window was saved and its cut is not whole: $records\n")
        return listOfNotNull(records, others.trimBefore(moment)).joinToString("; ").ifEmpty { null }
    }

    /** Why this save cannot delete what it was asked to, or null when it can. */
    private fun refusal(window: HistoryWindow, held: HistoryHeld, moment: Long?): JsonReply? {
        val allowed = cutoff(window)
        return when {
            moment == null -> null
            held.readError != null -> {
                // The row reads "Not saved" and the cause goes to the log, where every source
                // sentence goes. The console re-asks the read and redraws the
                // band, because the count on the button was the wrong count.
                log("[history] a save was refused: " + NOT_WHOLE + held.readError + "\n")
                refuse(HttpStatusCode.ServiceUnavailable, NOT_WHOLE + held.readError)
            }
            allowed == null || moment > allowed ->
                refuse(HttpStatusCode.Conflict, "that is not where this window cuts; read the history again")
            else -> null
        }
    }

    /** What a save body asked for. [Asked.window] is null when the body named no window splice
     *  understands, and [Asked.word] is then what it did name, for the refusal to quote. [Asked.badMoment] is a moment
     *  it named that is not one: the cut it asked for cannot be made, and a save without that cut is not what it asked. */
    private fun asked(request: String): Asked {
        val read = Cancellables.runCatchingCancellable { json.parseToJsonElement(request).jsonObject }
            .onFailure { log("[history] a save body that is not JSON was refused: ${SafeFailureText.render(it)}\n") }
        val document = read.getOrNull() ?: return Asked(null, null, "")
        val word = (document["days"] as? JsonPrimitive)?.content.orEmpty()
        val named = document[MOMENT]?.takeUnless { it is JsonNull }
        val moment = (named as? JsonPrimitive)?.longOrNull
        val badMoment = if (moment == null) named?.toString() else null
        return Asked(HistoryWindowWords.of(word, zone), moment, word, badMoment)
    }

    /** [window] is the one being chosen when a read proposes one, else the one in force. */
    private fun body(window: HistoryWindow, held: HistoryHeld, cut: HistoryCut?): String =
        JsonWire.string(
            buildJsonObject {
                put("window", spelled(window))
                putJsonObject("held") {
                    put("turns", held.turns)
                    put(BYTES, held.bytes)
                    put("oldest_epoch_ms", held.oldestMs)
                }
                putJsonArray("days") { held.days.forEach { day -> add(buildJsonObject { put(BYTES, day.bytes) }) } }
                put("rate_bytes_per_month", rate(held))
                cut?.let { put("cut", spelled(it)) }
                // Said where every figure above it is: a reading that is not whole cannot be read as
                // a total, and it is the same sentence that refuses a deletion counted on it.
                held.readError?.let { put("reason", NOT_WHOLE + it) }
            },
        )

    private fun spelled(window: HistoryWindow): JsonObject = buildJsonObject {
        put("days", window.days)
        put("forever", window.forever)
        put("nothing", window.nothing)
    }

    private fun spelled(cut: HistoryCut): JsonObject = buildJsonObject {
        put("cutoff_epoch_ms", cut.cutoffMs)
        put("turns", cut.turns)
        put(BYTES, cut.bytes)
    }

    /** Where this window cuts. On the hour, because the window says so and every reader of it gets
     *  the same answer: the count this hands out and the cut a save makes cannot disagree. */
    private fun cutoff(window: HistoryWindow): Long? = window.cutoffMs(clock())

    /** What a month of writing at the last week's pace occupies. */
    private fun rate(held: HistoryHeld): Long =
        held.bytesSince(clock() - RATE_WINDOW_DAYS.days.inWholeMilliseconds) * RATE_MONTH_DAYS / RATE_WINDOW_DAYS

    /** The refusal for a window that is neither days nor forever, quoting what arrived. */
    private fun notAWindow(value: String?): JsonReply =
        refuse(HttpStatusCode.BadRequest, "$NOT_A_WINDOW \"${value.orEmpty()}\"")

    private fun refuse(status: HttpStatusCode, why: String): JsonReply =
        JsonReply(status, JsonWire.string(buildJsonObject { put("error", why) }))

    private data class Asked(
        val window: HistoryWindow?,
        val deleteBefore: Long?,
        val word: String,
        val badMoment: String? = null,
    )
}
