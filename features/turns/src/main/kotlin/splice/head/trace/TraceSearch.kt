// NEW: Oct 10, 2026 — the search over what was sent and what came back (BUILD.md, "Requests: search what was sent
// and what came back"). One head's trace, newest line first, until it has [TraceSearchAsk.limit] hits, has read back
// to [TraceSearchAsk.since], or has spent its time: each ended turn's client body (what Claude Code sent splice) and
// answer body (what splice handed back) are read ONE TURN AT A TIME, searched, and let go, so a month of 2-3 MB
// conversations is never held.
//
// IT SAYS HOW FAR IT GOT. A search that stops on its time or its limit has not looked at the older turns, and an empty
// answer from it is not "nothing was ever sent": [TraceFound.backTo] is the time of the oldest turn it read and
// [TraceFound.stoppedOn] says why it stopped, so the page can say "searched back to 3:14 PM" and never draw the
// older silence as an absence.
//
// A TURN IS ONE HIT, however many times its bodies carry the words. A conversation is sent whole with every request, so
// a prompt typed once is in the body of every later request of its session; a hit on "sent" shows the LAST place the
// words stand, the newest part of the conversation, which is the part this request added.
//
// A HIT CARRIES ITS TURN'S OWN ENDING ([TraceEnding]): a search reaches turns the perf window has long since cut, and a
// hit the page could not draw is a hit the page would have to drop.
package splice.head.trace

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.memory.HeapCapacityException
import splice.core.memory.HeapReservations
import splice.core.memory.HeapText
import splice.core.storage.DayFiles
import splice.core.storage.DayGenerations
import splice.core.storage.DayLine
import splice.core.storage.DayLineCursor
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.head.trace.body.TraceBodies
import splice.head.trace.body.TraceBodyReaders
import splice.head.trace.body.TraceBodySelection
import splice.head.trace.body.TraceChunkDecoder
import splice.head.trace.body.TracePackFormat
import splice.upstream.memory.JvmHeap
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

// why: the words either side of a match that make the snippet readable on one line of the list
private const val SNIPPET_AROUND_CHARS = 36

// why: a request that answers in seconds must not hold a page open for a month of conversations; the page asks
// again for the older ones from where this stopped
internal const val TRACE_SEARCH_BUDGET_MS: Long = 12_000L

// why: the shortest text that is a search and not a letter; one character matches every body
internal const val TRACE_SEARCH_MIN_CHARS: Int = 2

// why: a page of a list is a few dozen requests, and this is how many a search answers with unless it is asked for more
internal const val SEARCH_DEFAULT_LIMIT: Long = 25L

// why: a hundred is the most one search is worth reading, and each hit costs a body read
internal const val SEARCH_MAX_LIMIT: Long = 100L

internal const val SEARCH_TOO_SHORT = "q must be at least 2 characters"
internal const val SEARCH_BAD_SINCE = "since must be a non-negative epoch-ms instant"
internal const val SEARCH_BAD_LIMIT = "limit must be a whole number above zero"

/** What one search asked of the store, once its parameters are read. */
internal data class TraceSearchAsk(val needle: String, val since: Long, val limit: Int)

/** A search's parameters, or the sentence naming the one it could not read. */
internal sealed class TraceSearchRead {
    data class Read(val ask: TraceSearchAsk) : TraceSearchRead()

    data class Refused(val message: String) : TraceSearchRead()
}

/** Reads the parameters of one search. A value spelled wrong is REFUSED by name, never replaced by its default. */
internal class TraceSearchReader {
    fun read(query: TraceSearchQuery): TraceSearchRead {
        val needle = query.q?.trim().orEmpty()
        val since = whole(query.since, 0L, 0L)
        val limit = whole(query.limit, SEARCH_DEFAULT_LIMIT, 1L)
        return when {
            needle.length < TRACE_SEARCH_MIN_CHARS -> TraceSearchRead.Refused(SEARCH_TOO_SHORT)
            since == null -> TraceSearchRead.Refused(SEARCH_BAD_SINCE)
            limit == null -> TraceSearchRead.Refused(SEARCH_BAD_LIMIT)
            else -> TraceSearchRead.Read(TraceSearchAsk(needle, since, limit.coerceAtMost(SEARCH_MAX_LIMIT).toInt()))
        }
    }

    /** [text] as a whole number at least [min], [default] when it is blank, null when it is neither. */
    private fun whole(text: String?, default: Long, min: Long): Long? =
        if (text.isNullOrBlank()) default else text.toLongOrNull()?.takeIf { it >= min }
}

/** Which of a turn's two bodies a hit is in. */
internal enum class TraceSide(val wire: String) { SENT("sent"), RETURNED("returned") }

/** What a turn's own ending records, enough to draw its row without the perf file. */
internal data class TraceEnding(
    val outcome: String?,
    val model: String?,
    val compact: Boolean,
    val attempts: Long?,
    val counters: Map<String, Long>,
    val marks: Map<String, Long>,
)

/** One turn whose body holds the words, with the stretch around them and what its ending recorded. */
internal data class TraceHit(
    val turn: String,
    val at: Long,
    val session: String?,
    val side: TraceSide,
    val text: String,
    val ending: TraceEnding,
)

/** Why a search stopped before the oldest line of the store. */
internal enum class TraceStop(val wire: String) { LIMIT("limit"), TIME("time") }

/** The hits, newest first, and how far back the search read: [backTo] is the oldest ended turn it opened, null when
 *  it opened none, and [stoppedOn] is why it stopped early, null when it read back to the window's start. */
internal data class TraceFound(
    val hits: List<TraceHit>,
    val backTo: Long?,
    val stoppedOn: TraceStop?,
)

/** A turn record placed by its stamp: the turn it ends and when it was written. */
private data class Placed(val id: String, val at: Long, val stamp: TraceStamp, val line: DayLine)

/** A full page is provisional until every owner is exhausted or has reached its oldest hit. */
private class SearchPage(private val limit: Int) {
    // A failed provisional body might have matched. It occupies a slot until strictly newer hits
    // displace it; if it survives the merge, the caller must receive the original failure.
    private data class Candidate(val at: Long, val result: Result<TraceHit?>)

    private val ranked = ArrayList<Candidate>()
    private var oldest: Long? = null
    private var limited = false

    /** Call only when there is an unread row. Filling the page at EOF is not an early stop. */
    fun needsRow(bound: Long?): Boolean {
        val needed = bound == null || ranked.size < limit || bound > ranked.last().at
        if (!needed) limited = true
        return needed
    }

    fun searched(at: Long, result: Result<TraceHit?>) {
        if (result.isSuccess) {
            oldest = minOf(oldest ?: at, at)
            if (result.getOrThrow() == null) return
        }
        if (ranked.size == limit) {
            ranked.removeAt(ranked.lastIndex)
            limited = true
        }
        val before = ranked.indexOfFirst { it.at < at }
        ranked.add(if (before < 0) ranked.size else before, Candidate(at, result))
    }

    fun found(): TraceFound {
        val hits = ranked.mapNotNull { it.result.getOrThrow() }
        return if (limited) TraceFound(hits, hits.last().at, TraceStop.LIMIT) else TraceFound(hits, oldest, null)
    }

    fun foundOnTime(hasUnboundedPending: Boolean, highestPending: Long?): TraceFound {
        val hits = ArrayList<TraceHit>(ranked.size)
        var cut: Long? = null
        for (candidate in ranked) {
            val failure = candidate.result.exceptionOrNull()
            if (failure != null) {
                if (!isUnresolved(candidate.at, hasUnboundedPending, highestPending)) throw failure
                cut = candidate.at
                break
            }
            val hit = candidate.result.getOrNull()
            if (hit != null) hits += hit
        }
        return TraceFound(hits, timedOutBackTo(cut, hits), TraceStop.TIME)
    }

    private fun isUnresolved(at: Long, hasUnbounded: Boolean, highest: Long?): Boolean =
        hasUnbounded || (highest != null && highest > at)

    private fun timedOutBackTo(cut: Long?, hits: List<TraceHit>): Long? =
        if (cut == null) oldest else oldest?.takeIf { it > cut } ?: hits.lastOrNull()?.at
}

private enum class ScanStep { ACTIVE, DONE, TIME }

internal class TraceSearch(
    private val ask: TraceSearchAsk,
    private val clock: WallClock,
    private val json: Json,
    private val heap: HeapReservations = JvmHeap.budget,
    decoder: TraceChunkDecoder = TraceChunkDecoder(TracePackFormat::decode),
) {
    private val started = clock()
    private val stamps = TraceStamps(json, heap)
    private val bodies = TraceBodies(heap = heap, decoder = decoder)
    private val whitespace = Regex("""\s+""")
    private val page = SearchPage(ask.limit)
    private val active = ArrayList<Source>()

    suspend fun read(stores: List<DayFiles>): TraceFound {
        val context = currentCoroutineContext()
        return Cancellables.withCleanup(::closeRemaining) {
            stores.forEach { active += Source(it) }
            merge(context)
        }
    }

    /** Only active owners may hold a day index against this search's shared read allowance. */
    private fun retire(owner: Source) {
        active.remove(owner)
        owner.close()
    }

    /** On time, failure or cancellation, release every remaining owner even if a close fails. */
    private fun closeRemaining() {
        val owner = active.lastOrNull() ?: return
        Cancellables.withCleanup(::closeRemaining) { retire(owner) }
    }

    /** Before a speculative body read, give unresolved owners a metadata-only round to settle it.
     *  Never wait for a whole backlog: even an unfinished store must yield to a ready turn. */
    private fun merge(context: CoroutineContext): TraceFound {
        val order = compareBy<Source> { it.turn?.at }
        var waiting: Placed? = null
        while (active.isNotEmpty()) {
            if (!advance(context)) return timedOut()
            val newest = active.maxWithOrNull(order)
            val turn = newest?.turn ?: continue
            val provisional = hasPendingBefore(turn.at)
            if (provisional && waiting !== turn) {
                waiting = turn
            } else {
                if (expired(context)) return timedOut()
                admit(newest, turn, provisional)
                waiting = null
            }
        }
        return page.found()
    }

    private fun timedOut(): TraceFound {
        val hasUnbounded = active.any { it.pendingCeiling() == null }
        val highest = if (hasUnbounded) null else active.mapNotNull { it.pendingCeiling() }.maxOrNull()
        return page.foundOnTime(hasUnbounded, highest)
    }

    private fun hasPendingBefore(at: Long): Boolean = active.any { it.mayPrecede(at) }

    /** Reclaim cached pack indexes from idle peer owners before reporting heap pressure on a multi-owner search. */
    private fun releasePeerReaders(except: Source): Boolean {
        var released = false
        active.forEach { owner ->
            if (owner !== except && owner.releaseReaders()) released = true
        }
        return released
    }

    private fun admit(owner: Source, turn: Placed, provisional: Boolean) {
        val result = owner.take(turn)
        val failure = result.exceptionOrNull()
        if (failure != null) {
            if (!provisional) throw failure
            // Either this failure survives, or all older turns here are also outside the page.
            retire(owner)
        }
        page.searched(turn.at, result)
    }

    private fun advance(context: CoroutineContext): Boolean {
        var index = 0
        while (index < active.size) {
            val owner = active[index]
            when (owner.advance(context)) {
                ScanStep.DONE -> retire(owner)
                ScanStep.TIME -> return false
                ScanStep.ACTIVE -> index++
            }
        }
        return true
    }

    private fun expired(context: CoroutineContext): Boolean {
        context.ensureActive()
        return clock() - started >= TRACE_SEARCH_BUDGET_MS
    }

    private inner class Source(store: DayFiles) : AutoCloseable {
        private val lines = DayLineCursor(store)
        private var readers = TraceBodyReaders(heap)
        private var file: Path? = null
        private var through: Long? = null
        var turn: Placed? = null
            private set

        /** Upper bound on any unread or unadmitted turn on this source; null when unbounded. */
        fun pendingCeiling(): Long? = turn?.at ?: through

        /** Any unread or unadmitted turn on this source that could rank ahead of [at]. */
        fun mayPrecede(at: Long): Boolean = pendingCeiling()?.let { it > at } ?: true

        /** Discover whether a row remains before reporting either stop. Only an ended turn
         *  bounds the search: an attempt may have been stamped before a newer completion. */
        fun advance(context: CoroutineContext): ScanStep {
            if (turn == null) {
                context.ensureActive()
                val line = lines.next()
                if (line == null || !page.needsRow(through)) return ScanStep.DONE
                if (expired(context)) return ScanStep.TIME
                moveTo(line.file)
                turn = placed(line)
            }
            val at = turn?.at
            return when {
                at == null -> ScanStep.ACTIVE
                at < ask.since || !page.needsRow(at) -> ScanStep.DONE
                else -> ScanStep.ACTIVE
            }
        }

        private fun placed(line: DayLine): Placed? {
            val stamp = stamps.of(line)?.takeIf { it.isTurnRecord } ?: return null
            val at = stamp.at ?: return null
            return stamp.placedId?.let { Placed(it, at, stamp, line) }
        }

        /** Rotations change the JSONL path, not the day's body packs or their validated boundaries. */
        private fun moveTo(next: Path) {
            if (file == next) return
            val previous = file
            file = next
            if (previous != null && day(previous) != day(next)) {
                readers.close()
                readers = TraceBodyReaders(heap)
            }
        }

        private fun day(path: Path): String = DayGenerations.base(path.fileName.toString())

        fun releaseReaders(): Boolean {
            if (!readers.isOpen()) return false
            readers.close()
            readers = TraceBodyReaders(heap)
            return true
        }

        fun take(next: Placed): Result<TraceHit?> {
            turn = null
            through = next.at
            val first = readHit(next)
            if (first.exceptionOrNull() !is HeapCapacityException || !releasePeerReaders(this)) return first
            // Reset this owner's reader cache too so a cached open failure cannot replay after reclaiming peer memory.
            releaseReaders()
            return readHit(next)
        }

        private fun readHit(next: Placed): Result<TraceHit?> =
            Cancellables.withCleanup({ readers.clearLiterals() }) {
                Cancellables.runCatchingCancellable { hit(next, readers) }
            }

        override fun close() = lines.use { readers.close() }
    }

    private fun hit(turn: Placed, readers: TraceBodyReaders): TraceHit? {
        val line = turn.line
        if (line.byteSize >= Int.MAX_VALUE) throw HeapCapacityException()
        return line.bytes().use { input ->
            HeapText.Reader.read(input, line.byteSize, heap).use { staged ->
                val record = json.parseToJsonElement(staged.text).jsonObject
                val selected = bodies.selected(record, line.file, readers, TraceBodySelection.RECORDS)
                val sent = around(selected, "client", true)?.let { TraceSide.SENT to it }
                val found = sent ?: around(selected, "answer", false)?.let { TraceSide.RETURNED to it }
                found?.let { (side, text) ->
                    TraceHit(turn.id, turn.at, JsonScalars.str(turn.stamp.session), side, text, endingOf(selected))
                }
            }
        }
    }

    private fun endingOf(record: JsonObject): TraceEnding {
        val perf = record["perf"] as? JsonObject
        return TraceEnding(
            outcome = JsonScalars.str(record["outcome"]),
            model = JsonScalars.str(record["model"]),
            compact = JsonScalars.str(record["compact"]) == "true",
            attempts = JsonScalars.long(record, "attempts"),
            counters = numbers(perf?.get("counters")),
            marks = numbers(perf?.get("marks")),
        )
    }

    private fun numbers(block: JsonElement?): Map<String, Long> {
        val obj = block as? JsonObject ?: return emptyMap()
        return buildMap { obj.keys.forEach { name -> JsonScalars.long(obj, name)?.let { put(name, it) } } }
    }

    /** The words around the match in the body of [section], on one line: its newest place when [last] (the part of a
     *  conversation a request added), its first otherwise. Null when the body is not here or does not hold them. */
    private fun around(record: JsonObject, section: String, last: Boolean): String? {
        val text = JsonScalars.str((record[section] as? JsonObject)?.get("body")) ?: return null
        val needle = ask.needle
        val at = if (last) text.lastIndexOf(needle, ignoreCase = true) else text.indexOf(needle, ignoreCase = true)
        if (at < 0) return null
        val from = (at - SNIPPET_AROUND_CHARS).coerceAtLeast(0)
        val to = (at + needle.length + SNIPPET_AROUND_CHARS).coerceAtMost(text.length)
        return text.substring(from, to).replace(whitespace, " ")
    }
}
