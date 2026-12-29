// NEW: V4-244 — each client session's running total, kept as its perf rows are appended, so the
// status line prices a session of any length without reading the log.
//
// WHY NOT THE TAIL. PerfStats reads the last 256 KiB of the head's perf log. On the real claudex log
// that is 469 rows, and 30 of its 59 sessions ran longer (one ran 252 hours and 23548 rows), so their
// figure was a lower bound (V4-240 review, finding 4c). Re-reading 64 MB per status-line tick is not
// an option. This is EconomicsStore's O(1)-per-turn accumulator keyed by session instead of by hour:
// the same coalesced atomic replace, the same best-effort doctrine (a turn never pays for, nor fails
// on, telemetry).
//
// FED BY THE APPEND. PerfStats.record hands this store each row it appends, so a total is the sum of
// its session's rows by construction. Each turn is priced then, by core's TurnPrice, at the card of
// the model it ran on (V4-240 review, 4b), and never as part of a sum, because a long-context tier
// bills one request by its own size. A turn with no card is kept unpriced; a turn that spent nothing
// (a local refusal) is not a turn to price, the rule SessionCost's tail path follows.
//
// WHAT A TOTAL MAY CLAIM. [since] is when this store began counting: every row appended since then is
// in a total. A total is born carrying it as [PerfSessionTotal.fromMs], and a session that began
// earlier may have rows no total counted, so its figure stays a lower bound. Dropping a total (idle
// past SESSION_IDLE_RETENTION_MS, or past MAX_SESSION_TOTALS) moves [since] past that total's newest
// row, so the same session coming back is born after its lost rows and cannot claim them; a live total
// keeps the start it was born with. The file says whether a head stop wrote it last ("clean").
// Anything else (a kill, a crash, a failed final write) may have lost rows the file never saw: the
// last second's, by the debounce. Every row such a total does hold is its session's, so the totals
// are kept and each is moved to begin at this process's start: it claims every row since then and
// none before, and its session reads as a lower bound with the figure it had (SessionCost). Until
// Nov 12, 2026 these totals started over, and after each of two machine stops in two days a session
// days long was priced from the last rows of the head's log alone. A corrupt file still starts over.
//
// WHOSE TOTAL IT IS. A total is kept under its session's full id. Until Dec 29, 2026 it was kept under the id's first
// 8 characters, which sessions started within about a minute of each other share when their ids are UUIDv7, and each
// then read the others' cost as its own. A file from before then still reads: a session with no total of its own reads
// the one under its tag, and takes that total over at its next row. What such a total mixed cannot be separated, so a
// second session with the tag starts its own, which claims no row the old total may hold.
package splice.head.perf

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.json.SpliceJson
import splice.core.model.TurnBill
import splice.core.model.TurnPrice
import splice.core.perf.PerfModelGaps
import splice.core.perf.PerfModelTotal
import splice.core.perf.PerfSessionTotal
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.io.CoalescedFlush
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** A session idle this long loses its total: longer than the longest session measured (252 hours on
 *  the claudex log, 2026-09-25), so a live session never does. */
internal const val SESSION_IDLE_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

/** The most totals one head keeps, least recently active dropped first: about three months of the
 *  claudex head's sessions, and a file of tens of KiB. */
internal const val MAX_SESSION_TOTALS = 256

// A corrupt-file guard with headroom: MAX_SESSION_TOTALS totals of a few models each are well under it.
private const val TOTALS_MAX_FILE_BYTES = 4L * 1024 * 1024

// why: EconomicsStore's debounce, so a burst of turns costs one write a second, not one write a turn.
private const val TOTALS_FLUSH_DELAY_MS = 1_000L

/** One session's total as the store keeps it, with the ts of its newest row. */
private data class Kept(val total: PerfSessionTotal, val lastMs: Long)

/** What the file held: whether a head stop wrote it last, when its counting began, each session's total. */
private data class Loaded(val clean: Boolean, val since: Long, val sessions: List<Pair<String, Kept>>) {
    /** These totals begun again at [at]: what each counted stays, and it claims no row from before then (the
     *  header's "what a total may claim"). */
    fun fromStart(at: Long): Loaded = Loaded(
        clean = false,
        since = at,
        sessions = sessions.map { (id, kept) -> id to kept.copy(total = kept.total.copy(fromMs = at)) },
    )
}

public class SessionTotals(
    private val file: Path,
    /** The head's pricer, the one its EconomicsStore prices the hour with. */
    private val price: TurnPrice,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    private val json = SpliceJson.ignoreUnknown
    private val bornAt = clock()
    private val lock = Any()
    private val ioLock = Any()

    // Guarded by [lock]. Insertion order is recency: a session is re-inserted on each of its rows. The key is the
    // session's full id, or the tag an older file kept it under until its next row.
    private val sessions = LinkedHashMap<String, Kept>()
    private var since = 0L
    private var loaded = false
    private var version = 0L

    /** The file on disk says clean: a head stop wrote it ([flushNow]) or boot just loaded one that way.
     *  The next [add] must say it is not, so it writes through instead of waiting out the debounce. */
    private var closed = false

    /** A delete suppresses even a head-stop flush until a new priced turn is added. Guarded by [lock]. */
    private var deleted = false

    @Volatile
    private var persistedVersion = -1L

    /** The version at which a trim last dropped a session. The file owes the person that cut until a write at or
     *  past it lands. It starts where [persistedVersion] does, so a store that never trimmed owes nothing.
     *  Guarded by [lock]. */
    private var trimmedVersion = -1L
    private val writeScheduled = AtomicBoolean(false)

    /** Guarded by [ioLock]: the last write failed. The flush retries itself, so only the first failure of
     *  a streak is logged, and a write that lands ends the streak (V4-293). */
    private var failing = false

    /** Fold one appended row into its session's total. Memory plus an enqueue, so it never blocks
     *  the turn; the first row after a head stop writes the file through, marked not clean. */
    public fun add(
        sessionId: String,
        model: String,
        counters: Map<String, Long>,
        rowTs: Long,
        pricedBy: TurnPrice? = null,
    ) {
        if (sessionId.isEmpty()) return
        if (!TurnBill.isCounted(counters)) return
        val usd = (pricedBy ?: price).usd(model, counters, rowTs)
        val reopened = synchronized(lock) {
            loadUnderLock()
            dropIdleUnderLock()
            val kept = sessions.remove(sessionId) ?: takeTaggedUnderLock(sessionId)
                ?: Kept(PerfSessionTotal(since, emptyMap()), rowTs)
            val models = kept.total.models + (model to folded(kept.total.models[model], counters, usd))
            sessions[sessionId] = Kept(kept.total.copy(models = models), maxOf(kept.lastMs, rowTs))
            while (sessions.size > MAX_SESSION_TOTALS) dropUnderLock(sessions.keys.first())
            version += 1
            deleted = false
            closed.also { closed = false }
        }
        if (reopened) persist(clean = false) else schedule()
    }

    /** [sessionId]'s own total, or the one an older file kept under its tag while it has none of its own. Null for a
     *  session with no counted row, and for an empty id. */
    public fun totalFor(sessionId: String): PerfSessionTotal? {
        if (sessionId.isEmpty()) return null
        return synchronized(lock) {
            loadUnderLock()
            (sessions[sessionId] ?: sessions[sessionId.take(SESSION_TAG_CHARS)])?.total
        }
    }

    /** The totals to stable storage, marked clean: called at head stop, after its turns drained. A head
     *  that counted nothing since boot has not read its file yet, so the read comes first: writing the
     *  empty in-memory state would replace the saved totals at every restart. */
    public fun flushNow() {
        synchronized(lock) {
            loadUnderLock()
            closed = true
        }
        persist(clean = true)
    }

    /** The IO-only monitor lets a pending flush finish before removing its file. After removal,
     *  no captured pre-delete snapshot may restore a session the operator discarded. */
    public fun deleteKept(): Boolean {
        val at = clock()
        return synchronized(ioLock) {
            val removed = Files.deleteIfExists(file)
            synchronized(lock) {
                sessions.clear()
                since = at
                loaded = true
                deleted = true
                version += 1
                persistedVersion = maxOf(persistedVersion, version)
            }
            removed
        }
    }

    /**
     * Drop every session whose last row is older than [momentMs], and say how many went.
     *
     * The save on Settings > Your data reaches these too: a session whose
     * last activity is before the cut loses its totals, and one active inside the window keeps them,
     * because that is live work. Resumability is deliberately NOT the test: nearly every session is
     * resumable for as long as its transcript exists, so that exception would keep months of spend
     * for someone who chose "Today only". An old session resumed later starts its total again from
     * the resume, which is what [since] is for. [dropIdleUnderLock]'s thirty days still applies on
     * every append, so the SHORTER of the two cuts wins and nothing is left behind either way.
     *
     * The promise is about the FILE, as EconomicsStore.trimBefore's is: the next start reads it. A cut the file
     * could not take is thrown with the write's own failure, so the save names this store, and the ordinary flush
     * goes on retrying it. Until one lands, a later call finishes the cut even when it drops nothing itself.
     */
    public fun trimBefore(momentMs: Long): Int {
        val (dropped, owed) = synchronized(lock) {
            loadUnderLock()
            val going = sessions.filterValues { it.lastMs < momentMs }.keys.toList()
            going.forEach(::dropUnderLock)
            if (going.isNotEmpty()) {
                version += 1
                trimmedVersion = version
            }
            going.size to trimmedVersion
        }
        // persist(clean = false), never flushNow: `clean` is the mark a head STOP leaves, and writing
        // it from a running daemon would tell the next boot this file was closed properly when it
        // was not. The write is immediate because a page reading straight after the yes must not be
        // served the old file. A turn appended meanwhile makes this snapshot stale and persist passes
        // it over, so the write is taken again from the newer totals.
        while (owed > persistedVersion) {
            persist(clean = false)?.let { failure ->
                schedule()
                throw failure
            }
        }
        return dropped
    }

    private fun folded(prev: PerfModelTotal?, counters: Map<String, Long>, usd: Double?): PerfModelTotal {
        val p = prev ?: PerfModelTotal(0, 0, 0, 0, 0, usd = 0.0, gaps = PerfModelGaps())
        val buckets = TurnBill.total(counters)
        return PerfModelTotal(
            turns = p.turns + 1,
            inTokens = p.inTokens + buckets.input + buckets.cacheRead + buckets.cacheWrite,
            cachedTokens = p.cachedTokens + buckets.cacheRead,
            cacheWriteTokens = p.cacheWriteTokens + buckets.cacheWrite,
            outTokens = p.outTokens + buckets.output,
            usd = p.usd + (usd ?: 0.0),
            gaps = PerfModelGaps(
                unpricedTurns = p.gaps.unpricedTurns + if (usd == null) 1 else 0,
                unreportedUsageTurns = p.gaps.unreportedUsageTurns + if (TurnBill.fullyReported(counters)) 0 else 1,
            ),
        )
    }

    private fun dropIdleUnderLock() {
        val cutoff = clock() - SESSION_IDLE_RETENTION_MS
        sessions.filterValues { it.lastMs < cutoff }.keys.forEach(::dropUnderLock)
    }

    /** Drop the total kept under [key], and move [since] past its newest row so no later total claims its rows. */
    private fun dropUnderLock(key: String) {
        val kept = sessions.remove(key) ?: return
        since = maxOf(since, kept.lastMs + 1)
    }

    /** The total an older file kept under [sessionId]'s tag, taken from there for it to go on with. [since] moves
     *  past its newest row as for a dropped one: another session with that tag may have rows in it. */
    private fun takeTaggedUnderLock(sessionId: String): Kept? {
        val tag = sessionId.take(SESSION_TAG_CHARS)
        return sessions[tag]?.also { dropUnderLock(tag) }
    }

    private fun loadUnderLock() {
        if (loaded) return
        loaded = true
        val disk = readFromDisk()
        since = disk?.since ?: bornAt
        // A file a head stop closed carries the clean mark on disk until the first row after boot takes it away.
        closed = disk?.clean == true
        disk?.sessions?.sortedBy { (_, kept) -> kept.lastMs }?.forEach { (id, kept) -> sessions[id] = kept }
    }

    // DR-60 (class law): only PROVEN absence is the quiet first run. A file past the size guard and one
    // that will not read start over and say so. One no head stop closed keeps its totals from this
    // start (Loaded.fromStart) and says so, because they may be short of rows the file never saw.
    // Cold path: runs once.
    private fun readFromDisk(): Loaded? {
        val disk = Cancellables.runCatchingCancellable {
            val size = Files.size(file)
            if (size > TOTALS_MAX_FILE_BYTES) {
                startOver("is ${size}B, past the ${TOTALS_MAX_FILE_BYTES}B guard")
                null
            } else {
                TotalsFile.decode(json.parseToJsonElement(Files.readString(file)).jsonObject)
            }
        }.getOrElse { failure ->
            val genuinelyAbsent = failure is NoSuchFileException && !Files.exists(file, LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent) startOver("did not read (${SafeFailureText.render(failure)})")
            null
        }
        if (disk?.clean != false) return disk
        log(
            "[session-totals] $file was not closed by a head stop (a kill or a crash); its totals are kept and " +
                "count from this start, so a session begun before now reads as a lower bound\n",
        )
        return disk.fromStart(bornAt)
    }

    private fun startOver(why: String) {
        log("[session-totals] $file $why; totals start over, and a session begun before now reads as a lower bound\n")
    }

    private fun schedule() {
        CoalescedFlush.scheduleCoalesced(TOTALS_FLUSH_DELAY_MS, writeScheduled, file) { flushScheduled() }
    }

    internal fun flushScheduled() {
        persist(clean = false)
        writeScheduled.set(false)
        if (synchronized(lock) { version > persistedVersion }) schedule()
    }

    /** Why this write failed, or null: it landed, or it had nothing newer than the file to write. */
    private fun persist(clean: Boolean): Throwable? {
        val (encoded, v) = synchronized(lock) { TotalsFile.encode(clean, since, sessions) to version }
        return synchronized(ioLock) {
            // A snapshot captured before deletion is stale even if a head stop asked for clean.
            if (synchronized(lock) { deleted || v < version }) return null
            // A clean write goes out even at a version already written, because its mark is the news.
            if (v <= persistedVersion && !clean) return null
            Cancellables.runCatchingCancellable { SecureFile.writeAtomic0600(file, encoded) }
                .onSuccess {
                    persistedVersion = maxOf(persistedVersion, v)
                    failing = false
                }
                .onFailure { failure ->
                    if (!failing) {
                        log(
                            "[session-totals] $file could not be written (${SafeFailureText.render(failure)}); the " +
                                "totals stay in memory and the next flush tries again, so a restart before one " +
                                "lands starts them over\n",
                        )
                    }
                    failing = true
                }
                .exceptionOrNull()
        }
    }
}

/** The totals file's format, apart from the store's state and locking. Strict on purpose: a field that
 *  will not read fails the whole file, which then starts over. Dropping one session instead would let
 *  it come back with a start that claims its lost rows. Every failure is an
 *  IllegalArgumentException (require, requireNotNull, kotlinx's jsonObject and jsonPrimitive), the
 *  type the store's read catches. */
private object TotalsFile {
    fun decode(root: JsonObject): Loaded = Loaded(
        clean = field(root, "clean").jsonPrimitive.booleanOrNull == true,
        since = long(root, "since"),
        sessions = field(root, "sessions").jsonArray.map { kept(it.jsonObject) },
    )

    fun encode(clean: Boolean, since: Long, sessions: Map<String, Kept>): String = JsonWire.string(
        buildJsonObject {
            put("clean", clean)
            put("since", since)
            put(
                "sessions",
                buildJsonArray {
                    sessions.forEach { (id, kept) ->
                        add(
                            buildJsonObject {
                                put("session", id)
                                put("from", kept.total.fromMs)
                                put("last", kept.lastMs)
                                putJsonObject("models") {
                                    kept.total.models.forEach { (model, t) ->
                                        putJsonObject(model) {
                                            put("turns", t.turns)
                                            put("in_tokens", t.inTokens)
                                            put("cached_tokens", t.cachedTokens)
                                            put("cache_write_tokens", t.cacheWriteTokens)
                                            put("out_tokens", t.outTokens)
                                            put("cost_usd", t.usd)
                                            put("unpriced_turns", t.gaps.unpricedTurns)
                                            put("unreported_usage_turns", t.gaps.unreportedUsageTurns)
                                        }
                                    }
                                }
                            },
                        )
                    }
                },
            )
        },
    ) + "\n"

    private fun kept(o: JsonObject): Pair<String, Kept> {
        val models = field(o, "models").jsonObject.mapValues { (_, m) ->
            val t = m.jsonObject
            PerfModelTotal(
                turns = long(t, "turns"),
                inTokens = long(t, "in_tokens"),
                cachedTokens = long(t, "cached_tokens"),
                cacheWriteTokens = long(t, "cache_write_tokens"),
                outTokens = long(t, "out_tokens"),
                usd = field(t, "cost_usd").jsonPrimitive.double,
                gaps = PerfModelGaps(
                    unpricedTurns = long(t, "unpriced_turns"),
                    unreportedUsageTurns = t["unreported_usage_turns"]?.jsonPrimitive?.long ?: 0L,
                ),
            )
        }
        val id = field(o, "session").jsonPrimitive.content
        return id to Kept(PerfSessionTotal(long(o, "from"), models), long(o, "last"))
    }

    private fun long(o: JsonObject, key: String): Long = field(o, key).jsonPrimitive.long

    private fun field(o: JsonObject, key: String): JsonElement = requireNotNull(o[key]) { "no \"$key\"" }
}
