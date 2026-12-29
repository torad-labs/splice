// NEW: rolling trace-body capacity and body-only eviction shared across every head.
// 2026-10-26: admission listed and statted the trace directory for each new body chunk, compiled the date pattern
// for each directory entry and found the volume's mount again at each free-space probe, 3.85% of the daemon's
// allocation in an Oct 25 JFR. Now one lock hold lists the directory once and moves that listing by
// its own grants, listing again after its own deletions. The pattern and the pack endings are built once, and the
// default free-space probe keeps its FileStore.
// 2026-10-26, on review: a call joins the hold when its directory is the hold's on disk, however its path spells it.
// 2026-10-26, on review again: a hold whose own path the filesystem cannot resolve is the directory of no other
// spelling, so a call spelled otherwise lists its own directory and is decided as it would be outside the hold.
// 2026-12-24: a hold starts from the last one's listing while no name in the directory has changed since, and measures
// only the files a writer can still add to. Every trace record listed and measured each file of every day kept: 214 of
// them on that day, 12 of which could have grown.
package splice.storage

import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.io.JsonlForce
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileStore
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Rolling compressed body capacity shared by every head in a trace directory. */
public const val TRACE_BODY_MAX_BYTES: Long = 32L shl 30

/** Rolling JSONL index capacity shared by every head in a trace directory: past it the oldest completed day goes whole
 *  (Oct 12). The history window still bounds both; this keeps a busy window inside the disk. */
internal const val TRACE_INDEX_MAX_BYTES: Long = 16L shl 30

/** Trace bodies never consume the last 64 GiB of usable space on a large volume, nor the last twentieth of a volume
 *  where a twentieth is less. Until Nov 11, 2026 the floor was 64 GiB on every volume: a thirtieth of the 1.8 TiB disk
 *  it was sized on, and more than a laptop usually has free, where it refused every record from the first request. */
internal const val TRACE_BODY_MIN_FREE_BYTES: Long = 64L shl 30

/** The share of its volume a trace directory leaves free where that is less than the floor's 64 GiB. */
private const val TRACE_FLOOR_VOLUME_SHARE: Long = 20L

/** How much further down a request's own record may go than its prompts and answers: to an eighth of what those leave.
 *  Until Dec 21, 2026 both stopped at one floor, and 10,800 requests of one afternoon left no record at all on a disk
 *  with 60 GiB free, where a record is a line of a few KiB and the bodies are what fills a disk. */
private const val RECORD_FLOOR_DEPTH: Long = 8L

/** An eviction tombstone preserves the omission's reason without deleting the day's trace records. */
internal const val DAY_BODY_EVICTED_SUFFIX: String = ".bodies-evicted"

public const val BODY_BUDGET_EVICTED_REASON: String = "evicted by the body budget"

/** Why a write was refused below the free-space floor: a body, or the index line beside it. The floor's size follows
 *  these words, so the log and Settings say how much the disk has to have free. */
internal const val FLOOR_REACHED: String = "trace volume free-space floor reached"

internal const val INDEX_CAP_REACHED: String = "shared trace index budget exhausted by the day being written"

internal const val BODY_BUDGET_SPENT: String = "shared rolling trace body budget exhausted"

/** How a day's v2 and v1 body packs end: the day file's `.jsonl`, then the format's suffix. */
private const val DAY_PACK_V2_ENDING = ".jsonl$DAY_BODY_V2_SUFFIX"
private const val DAY_PACK_V1_ENDING = ".jsonl$DAY_BODY_SUFFIX"

// why: a directory changed twice within one tick of its filesystem's clock keeps one time for both changes, and the
// coarsest tick in use is FAT's two seconds, so a listing this close to a change may have missed a second one.
private const val SETTLED_AFTER_MS = 2_000L

/** A day file's name once any rolled generation is cut off, `<head>-<yyyy-MM-dd>.jsonl`, with its date. */
private val DAY_DATE = Regex(".+-(\\d{4}-\\d{2}-\\d{2})\\.jsonl")

/** The usable bytes on the volume containing a trace directory. */
public fun interface DayVolumeSpace {
    public fun available(dir: Path): Long

    /** The whole size of that volume. One that does not say reads as boundless, which leaves the floor at 64 GiB. */
    public fun total(dir: Path): Long = Long.MAX_VALUE
}

/** The usable space a trace directory's volume keeps: [minFreeBytes], or one part in [parts] of the volume where that is
 *  less. A volume that reports no size keeps [minFreeBytes]. */
private class VolumeFloor(private val minFreeBytes: Long, private val space: DayVolumeSpace, private val parts: Long) {
    fun of(dir: Path): Long {
        val share = space.total(dir).takeIf { it > 0 }?.div(parts) ?: minFreeBytes
        return minOf(minFreeBytes, share)
    }

    /** Whether [growth] more bytes would take [dir]'s volume under its floor. */
    fun below(dir: Path, growth: Long): Boolean {
        val floor = of(dir)
        return space.available(dir).let { it < floor || growth > it - floor }
    }

    /** Why a write below [dir]'s floor was refused, ending in the floor's size. */
    fun reached(dir: Path): String = "$FLOOR_REACHED: splice leaves ${of(dir)} B free"
}

/** A refused body remains explicit metadata, not a failed or partially readable trace record. */
public class DayBodyCapacityException(public val reason: String) : IOException(reason)

/** Admission and body-only eviction are serialized with every day index writer and purge. */
public class DayBodyBudget(
    public val maxBytes: Long = TRACE_BODY_MAX_BYTES,
    minFreeBytes: Long = TRACE_BODY_MIN_FREE_BYTES,
    space: DayVolumeSpace = KeptVolumeSpace(),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val force: JsonlForce = JsonlForce { _, channel -> channel.force(true) },
    private val indexMaxBytes: Long = TRACE_INDEX_MAX_BYTES,
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    // The listing this thread's outermost withLock keeps, absent outside one.
    private val held = ThreadLocal<DayHold>()

    // The last whole listing, which later holds start from while the directory's names stay as they were.
    @Volatile
    private var kept: DayListing? = null
    private val floor = VolumeFloor(minFreeBytes, space, TRACE_FLOOR_VOLUME_SHARE)
    private val recordFloor =
        VolumeFloor(minFreeBytes / RECORD_FLOOR_DEPTH, space, TRACE_FLOOR_VOLUME_SHARE * RECORD_FLOOR_DEPTH)

    init {
        require(maxBytes > 0)
        require(minFreeBytes >= 0)
    }

    /** Runs [action] under the lock every writer of [dir] takes first, so inside one hold only this budget changes
     *  the packs and index files it counts. The hold's first admission lists [dir], later ones add the hold's own
     *  grants to that listing, and a deletion lists again. A call joins the hold when its directory is [dir] on disk,
     *  however its path spells it. A [dir] the filesystem cannot resolve, which the lock still takes by its text, is
     *  the directory of no other spelling, so such a call lists its own. Bytes written without a grant inside the same
     *  hold, or admissions continued there after a granted write failed, go unseen until the hold ends. */
    public fun <T> withLock(dir: Path, action: DayDirectoryAction<T>): T = DayDirectoryLock(dir).withLock {
        if (held.get() != null) {
            action()
        } else {
            held.set(DayHold(dir))
            try {
                action()
            } finally {
                held.remove()
            }
        }
    }

    /** Existing chunks need no admission. Only new compressed bytes, including their framing, reach here. */
    public fun admit(pack: Path, bytes: Long): Unit = withLock(pack.parent) {
        require(bytes >= 0)
        val day = dayFile(pack)
        if (evicted(day)) throw DayBodyCapacityException(BODY_BUDGET_EVICTED_REASON)
        if (bytes > maxBytes) throw DayBodyCapacityException(BODY_BUDGET_SPENT)
        val hold = hold(pack.parent)
        val today = Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).toLocalDate()
        val active = dateOf(day.fileName.toString())
        while (!fits(pack.parent, hold.packs().sumOf { it.bytes }, bytes)) {
            // Saved days make room in the budget and nowhere else. A volume under its floor is as much other data's
            // doing as the trace's, so there the new body is refused, with the floor for its reason, and every saved
            // day stays. Until Nov 12, 2026 the floor removed days as the budget does. One machine's markers show
            // every day's bodies from Oct 29 to Nov 11 removed within three days of the day's end, half of them within
            // four hours, where a day's bodies are a small part of the budget and its log names the floor.
            if (floor.below(pack.parent, bytes)) throw DayBodyCapacityException(floor.reached(pack.parent))
            val days = hold.packs()
            val oldest = days.filter { it.date.isBefore(today) && it.date != active }.minByOrNull { it.date }
                ?: throw DayBodyCapacityException(BODY_BUDGET_SPENT)
            // A whole completed UTC day goes together, across every head and both body formats.
            val gone = days.filter { it.date == oldest.date }
            hold.changed()
            gone.forEach(::evict)
            log(
                "[trace] the prompts and answers saved on ${oldest.date} (UTC) were removed to keep the trace " +
                    "inside its $maxBytes B budget: ${gone.sumOf { it.bytes }} B in ${gone.size} file(s); " +
                    "their records stay\n",
            )
        }
        hold.granted(pack, bytes)
    }

    public fun evicted(day: Path): Boolean =
        Files.isRegularFile(marker(day), NOFOLLOW_LINKS)

    /** The index line [bytes] long that [day] takes. Below a free-space floor of its own, an eighth of the bodies',
     *  it is refused. Past the shared index cap the oldest completed UTC day goes whole, across every head (its index,
     *  every rolled generation and its bodies), never today nor the day being written. Null when the line may be
     *  written, else why not. Call under [withLock]. */
    public fun admitIndex(day: Path, bytes: Long): String? {
        if (recordFloor.below(day.parent, bytes)) return recordFloor.reached(day.parent)
        val today = Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).toLocalDate()
        val active = dateOf(day.fileName.toString())
        val hold = hold(day.parent)
        while (hold.index().values.sum() > indexMaxBytes - bytes) {
            val oldest = hold.index().keys.filter { it.isBefore(today) && it != active }.minOrNull()
                ?: return INDEX_CAP_REACHED
            hold.changed()
            removeDay(day.parent, oldest)
            // Until Nov 12, 2026 a whole day left here with nothing said anywhere; a day's bodies have had their line.
            log(
                "[trace] everything saved on $oldest (UTC), its request records with its prompts and answers, was " +
                    "removed to keep the request records inside their $indexMaxBytes B budget\n",
            )
        }
        hold.lined(active, bytes)
        return null
    }

    /** The listing this thread's hold keeps for [dir], or one of its own for a call outside any hold or for another
     *  directory. */
    private fun hold(dir: Path): DayHold = held.get()?.takeIf { it.lists(dir) } ?: DayHold(dir)

    /** Deletes every head's files of one day: the index, every rolled generation, its lock, its bodies and
     *  their markers. */
    private fun removeDay(dir: Path, date: LocalDate) {
        DirectoryEntries.of(dir).filter { file ->
            val day = DayGenerations.base(file.fileName.toString())
            daySiblings.any { suffix -> day.endsWith("-$date.jsonl$suffix") }
        }.forEach { Files.deleteIfExists(it) }
    }

    private fun fits(dir: Path, stored: Long, growth: Long): Boolean =
        stored <= maxBytes - growth && !floor.below(dir, growth)

    private fun evict(body: BodyDay) {
        // Both forces precede unlink: a crash cannot erase the omission's reason while keeping its deletion.
        writeMarker(marker(body.day))
        Files.deleteIfExists(body.pack)
    }

    private fun writeMarker(path: Path) {
        val temporary = path.resolveSibling("${path.fileName}.tmp")
        try {
            SecureFile.writeAtomic0600(temporary, BODY_BUDGET_EVICTED_REASON + "\n")
            FileChannel.open(temporary, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { force.force(temporary, it) }
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            FileChannel.open(path.parent, StandardOpenOption.READ).use { force.force(path.parent, it) }
        } finally {
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { Files.deleteIfExists(temporary) },
                "day_body_budget.delete_eviction_marker_temp",
                log,
            )
        }
    }

    private fun marker(day: Path): Path =
        day.resolveSibling(DayGenerations.base(day.fileName.toString()) + DAY_BODY_EVICTED_SUFFIX)

    private fun dayFile(pack: Path): Path = pack.resolveSibling(
        pack.fileName.toString().removeSuffix(DAY_BODY_V2_SUFFIX).removeSuffix(DAY_BODY_SUFFIX),
    )

    /** The date of the day file or rolled generation named [name], or null when it names no real UTC day. */
    private fun dateOf(name: String): LocalDate? {
        val date = DAY_DATE.matchEntire(DayGenerations.base(name))?.groupValues?.get(1) ?: return null
        return try {
            LocalDate.parse(date)
        } catch (failure: java.time.format.DateTimeParseException) {
            HandledFailures.record("day_body_budget.parse_day_date", failure, log)
            null
        }
    }

    private data class BodyDay(val day: Path, val date: LocalDate, val pack: Path, val bytes: Long)

    /** What a listing found in [dir], whose names last changed at [changed]: the [packs] and [index] bytes of the days
     *  that are over, and the [growing] files of the others, which each hold measures for itself. */
    private data class DayListing(
        val dir: Path,
        val changed: FileTime,
        val packs: List<BodyDay>,
        val index: Map<LocalDate, Long>,
        val growing: List<Path>,
    )

    /** One listing of [dir] for one hold of its lock: each dated body pack with its size, and each date's index bytes
     *  over every head and rolled generation. It is taken at first use, moved by the hold's own grants, and
     *  forgotten before a deletion, so the next use lists again. */
    private inner class DayHold(private val dir: Path) {
        private val packs = ArrayList<BodyDay>()
        private val index = HashMap<LocalDate, Long>()
        private var listed = false

        /** Whether [other] is the directory this listing reads, by the same text or as the same directory on disk. Not
         *  by the text alone: through a symlink and back up, that text names another one. The lock also takes a [dir]
         *  that no directory answers to, through a name that is not there, a regular file or a link to nothing and
         *  back up. The comparison then fails, and nothing is that directory on disk. */
        fun lists(other: Path): Boolean = other == dir || sameDirectory(other)

        private fun sameDirectory(other: Path): Boolean = try {
            Files.isDirectory(other) && Files.isSameFile(other, dir)
        } catch (failure: IOException) {
            HandledFailures.record("day_body_budget.same_directory_check", failure, log)
            false
        }

        /** Every dated body pack in [dir], of every head and both formats. */
        fun packs(): List<BodyDay> {
            list()
            return packs
        }

        /** Each date's index bytes in [dir]: every head's day file and its rolled generations. */
        fun index(): Map<LocalDate, Long> {
            list()
            return index
        }

        /** [bytes] granted to [pack], which its writer appends before anything in this hold is admitted again. */
        fun granted(pack: Path, bytes: Long) {
            if (!listed) return
            // By name: the pack is in this listing's one directory, however the caller's path spells it.
            val at = packs.indexOfFirst { it.pack.fileName == pack.fileName }
            if (at >= 0) {
                packs[at] = packs[at].copy(bytes = packs[at].bytes + bytes)
                grew(packs[at].date)
                return
            }
            val created = bodyDay(pack, pack.fileName.toString(), bytes)
            if (created != null) packs += created
        }

        /** A line of [bytes] granted to a day file dated [date], or to an undated one when it is null. */
        fun lined(date: LocalDate?, bytes: Long) {
            if (date == null) return
            if (listed) index[date] = index.getOrDefault(date, 0L) + bytes
            grew(date)
        }

        /** A day that kept listings count as over is written to after all. No name in [dir] changes with it, so its
         *  time is moved: every writer's next hold, in this process or another, lists again. */
        private fun grew(date: LocalDate) {
            if (date.isBefore(open())) Files.setLastModifiedTime(dir, FileTime.fromMillis(clock()))
        }

        /** The first day a writer may still add to: yesterday, as a record taken just before midnight is written
         *  after it. */
        private fun open(): LocalDate =
            Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)

        /** A file this listing counts is about to be deleted. The kept listing goes too, whatever time the directory
         *  shows afterwards: a deleted day that still counted would be deleted again without end. */
        fun changed() {
            listed = false
            kept = null
        }

        private fun list() {
            if (listed) return
            packs.clear()
            index.clear()
            val changed = lastChange()
            val last = kept?.takeIf { it.dir == dir && it.changed == changed }
            if (last != null) {
                packs += last.packs
                index += last.index
            }
            for (file in last?.growing ?: whole(changed)) count(file, file.fileName.toString())
            listed = true
        }

        /** Counts every file of the days that are over, keeps that for the holds after this one, and returns the files
         *  of the others: today's and yesterday's. */
        private fun whole(changed: FileTime?): List<Path> {
            val open = open()
            val (over, growing) = DirectoryEntries.of(dir).partition { file ->
                val name = file.fileName.toString()
                (bodyDay(file, name, 0L)?.date ?: dateOf(name))?.isBefore(open) ?: true
            }
            for (file in over) count(file, file.fileName.toString())
            val settled = changed != null && clock() - changed.toMillis() >= SETTLED_AFTER_MS
            kept = if (settled) DayListing(dir, changed, packs.toList(), index.toMap(), growing) else null
            return growing
        }

        /** When a file of [dir] last came, went or was replaced, or null where the filesystem does not say. */
        private fun lastChange(): FileTime? = try {
            Files.getLastModifiedTime(dir)
        } catch (failure: IOException) {
            HandledFailures.record("day_body_budget.last_change", failure, log)
            null
        }

        /** Counts [file], named [name], when it is a dated body pack or a dated index file, and only when it is a
         *  regular file. */
        private fun count(file: Path, name: String) {
            val body = bodyDay(file, name, 0L)
            val date = body?.date ?: dateOf(name) ?: return
            // The attribute-name overload: a class literal is reflection to kt-no-reflection-in-production.
            val attributes = Files.readAttributes(file, "basic:size,isRegularFile", NOFOLLOW_LINKS)
            if (attributes["isRegularFile"] != true) return
            val size = attributes["size"] as Long
            if (body != null) {
                packs += body.copy(bytes = size)
            } else {
                index[date] = index.getOrDefault(date, 0L) + size
            }
        }

        /** [file], named [name], as a body pack of [bytes] whose day file has a date, or null when it is none. */
        private fun bodyDay(file: Path, name: String, bytes: Long): BodyDay? {
            val suffix = when {
                name.endsWith(DAY_PACK_V2_ENDING) -> DAY_BODY_V2_SUFFIX
                name.endsWith(DAY_PACK_V1_ENDING) -> DAY_BODY_SUFFIX
                else -> return null
            }
            val day = name.removeSuffix(suffix)
            val date = dateOf(day) ?: return null
            return BodyDay(file.resolveSibling(day), date, file, bytes)
        }
    }

    /** The default free-space probe. It keeps the FileStore of the last directory asked about: building one reads the
     *  whole mount table, while its usable space and its size are each one statvfs of that directory's own path at each
     *  call, so every answer, and a missing directory's NoSuchFileException, is as fresh as a new store's. */
    private class KeptVolumeSpace : DayVolumeSpace {
        @Volatile
        private var kept: Pair<Path, FileStore>? = null

        override fun available(dir: Path): Long = store(dir).usableSpace

        override fun total(dir: Path): Long = store(dir).totalSpace

        private fun store(dir: Path): FileStore =
            kept?.takeIf { it.first == dir }?.second ?: Files.getFileStore(dir).also { kept = dir to it }
    }
}
