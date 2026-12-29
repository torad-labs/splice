// NEW: V4-444 (heap) — where a session's transcript is, found once rather than on every Sessions poll. A 60 s JFR profile
// of the installed daemon (Oct 3) put about 28% of 0.8 GB/s of allocation on the Sessions route:
// every row's activity line located its transcript by listing every directory under each projects tree (5,393 on the
// operator's machine) and statting <dir>/<id>.jsonl in each until it hit, and a session with no transcript walked all of
// them on every poll.
//
// THE WALK IS UNCHANGED: the first projects tree in the caller's root order wins, each tree is walked once however many
// root names reach it (symlinked heads resolve to the vanilla tree), and inside a tree the first directory holding the
// file wins (TranscriptReader's header has the measured reasons). What changes is how often it runs:
//
// A FOUND TRANSCRIPT is remembered by its roots and session id. The next lookup checks that the file is still there and
// that nothing moved in the trees ahead of it in root order: each tree's own time (a new project directory) and, when the
// session's working directory was known, its project directory in each (a new transcript there). A copy appearing ahead
// would win the walk, so either change sends the lookup back to finding it. A transcript in the first tree has nothing
// ahead of it and costs one stat. One the walk found outside the session's own project directory gives way to a copy in
// that directory in any tree, as a first lookup would choose, so that directory is checked in every tree. One a lookup
// found in a later tree without the session's working directory is not remembered: nothing then says where a copy ahead
// of it would land, so that lookup walks as before.
//
// THE SESSION'S OWN PROJECT DIRECTORY is tried before any walk when the caller knows the session's working directory:
// Claude Code files a transcript under `projects/<cwd with every character that is not a letter or digit as '-'>/`
// (27 of 27 transcripts of the live sessions on the a live machine, Oct 3). The probe trusts that placement: it takes
// the first tree whose own directory holds the transcript, and walks only when none does.
//
// A MISS is remembered with the modification times of every projects tree it walked and of the session's own project
// directory in each, and the walk runs again only when one of them moved. A new project directory moves its tree's time;
// a transcript Claude Code creates in an existing project directory moves that directory's time. So a transcript that
// appears after a miss is found on the next lookup, without walking the trees in between. A miss for a lookup that names
// no working directory is not remembered: nothing then says where a new transcript would land, so it walks as before.
// Both memories are bounded, least recently used first out.
//
// ONLY A NEW PROJECT DIRECTORY SENDS A REMEMBERED LOOKUP BACK TO THE WALK (Oct 13). A session's own project directory
// moves with every transcript Claude Code creates in it, and in a folder many sessions work in that is every few
// minutes: each move sent every remembered lookup for that folder through the walk of every project directory, and
// /api/sessions took 7 s warm and 23.5 s cold. A copy that appears in the session's own
// directory is exactly what the probe of that directory finds, so when only own directories moved, the probe runs and
// the walk does not. When a tree's own time moved, a new project directory may hold a copy, and the walk runs as before.
package splice.client.transcript

import splice.client.Keys
import splice.core.client.ClaudeProjectFolder
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** The file operations locating a transcript costs: the seam a test counts them through. */
internal interface TranscriptFiles {
    /** The directories directly inside [dir]; none when it is absent or unreadable. */
    fun directories(dir: Path): List<Path>

    fun isFile(path: Path): Boolean

    /** When [path] was last modified, in nanoseconds since the epoch, or null when it does not exist or cannot be read.
     *  Nanoseconds, so a transcript created in the same millisecond a miss was stamped still moves its directory. */
    fun modified(path: Path): Long?

    /** [dir] with every symlink resolved, or its absolute name when it does not exist. */
    fun realPath(dir: Path): Path
}

internal object DiskTranscriptFiles : TranscriptFiles {
    override fun directories(dir: Path): List<Path> =
        // An absent or unreadable projects tree holds no transcript, which is what Missing reports with every path
        // it searched.
        PathProbe.entries(dir).filter(Files::isDirectory)

    override fun isFile(path: Path): Boolean = Files.isRegularFile(path)

    override fun modified(path: Path): Long? =
        // A directory that does not exist has no time; null is recorded as its state, so its creation moves the stamp.
        PathProbe.modified(path)?.to(TimeUnit.NANOSECONDS)

    override fun realPath(dir: Path): Path =
        // A projects dir that does not exist has no real path; its absolute name keys it, and walking it finds nothing.
        PathProbe.resolved(dir) ?: dir.toAbsolutePath().normalize()
}

// why: well above the sessions one daemon lists at once, live and from history; past it the least recently used is
// forgotten and simply looked for again.
private const val REMEMBERED = 4096

internal class TranscriptLocator(private val files: TranscriptFiles = DiskTranscriptFiles) {
    private data class Key(val roots: List<Path>, val sessionId: String)

    /** The time of each directory a transcript appearing later would move, as it was when a lookup began: a projects
     *  tree's own (a new project directory) and, when the session's project directory name [own] was known, that
     *  directory in the tree (a new transcript in it). Null is a directory that did not exist; its creation moves it. */
    private data class Stamp(val times: Map<Path, Long?>, val own: String?) {
        /** The trees' own times alone: a new project directory, the one move the probe of [own] cannot cover. */
        fun trees(): Map<Path, Long?> =
            own?.let { name -> times.filterKeys { it.fileName?.toString() != name } } ?: times
    }

    /** A transcript found in tree [tree], with the [stamp] of every directory where a copy appearing would win. */
    private data class Found(val path: Path, val stamp: Stamp, val tree: Int)

    private data class Hit(val tree: Int, val path: Path)

    private val found = Remembered<Key, Found>()
    private val missed = Remembered<Key, Stamp>()

    /** The first candidate in root order (the header says how it is found and when the walk runs). */
    fun locate(roots: List<Path>, sessionId: String, cwd: String? = null): Path? {
        val key = Key(roots, sessionId)
        val own = cwd?.let(ClaudeProjectFolder::of)
        val known = found[key]
        if (known != null && trusted(known, own)) return known.path
        if (known != null) found.remove(key)
        val miss = missed[key]
        if (miss?.takeIf { it.own == own }?.let(::holds) == true) return null
        return search(key, own, standing(known, miss, own))
    }

    /** What a remembered lookup still says when no tree moved: the transcript where it was found, or [noHit] for a
     *  miss. Null sends the lookup through the walk. */
    private fun standing(known: Found?, miss: Stamp?, own: String?): Hit? =
        known?.takeIf { probed(it.stamp, own) && files.isFile(it.path) }?.let { Hit(it.tree, it.path) }
            ?: miss?.takeIf { probed(it, own) }?.let { noHit }

    /** Whether a remembered lookup for [own] needs only the probe of the session's own directories: no tree moved. */
    private fun probed(stamp: Stamp, own: String?): Boolean =
        own != null && stamp.own == own && stamp.trees().all { (dir, at) -> files.modified(dir) == at }

    /** The walk, with each tree's [Stamp] taken before it, so a transcript appearing during the walk is found by it or
     *  moves the stamp. [standing] stands in for the walk when no tree moved: the transcript still where it was found,
     *  or [noHit] for a miss. */
    private fun search(key: Key, own: String?, standing: Hit? = null): Path? {
        val trees = trees(key.roots)
        val times = trees.map { tree -> stampOf(tree, own) }
        val hit = chosen(trees, own, key.sessionId, standing)
        if (hit != null) {
            missed.remove(key)
            if (hit.tree == 0 || own != null) {
                found[key] = Found(hit.path, Stamp(rivals(hit, times, own), own), hit.tree)
            }
        } else if (own != null) {
            missed[key] = Stamp(merged(times), own)
        }
        return hit?.path
    }

    /** The session's own directory first; then the walk, or with no tree moved, what [standing] says it would find. */
    private fun chosen(trees: List<Path>, own: String?, sessionId: String, standing: Hit?): Hit? {
        val probe = own?.let { ownDirectory(trees, it, sessionId) }
        return when {
            probe != null -> probe
            standing == null -> walk(trees, sessionId)
            standing === noHit -> null
            else -> standing
        }
    }

    /** The [times] whose move means a copy may have appeared that wins over [hit]: every tree ahead of it, and, when the
     *  walk found it outside the session's [own] project directory, that directory in every tree. */
    private fun rivals(hit: Hit, times: List<Map<Path, Long?>>, own: String?): Map<Path, Long?> {
        val ahead = merged(times.take(hit.tree))
        if (own == null || hit.path.parent.fileName.toString() == own) return ahead
        return ahead + merged(times).filterKeys { it.fileName.toString() == own }
    }

    private fun merged(times: List<Map<Path, Long?>>): Map<Path, Long?> =
        times.fold(emptyMap()) { all, one -> all + one }

    /** A remembered transcript stands while it is a file and nothing moved ahead of it. One judged without the session's
     *  directory is judged again by a lookup that names it, so the copy a later directory holds is not missed. */
    private fun trusted(known: Found, own: String?): Boolean =
        (own == null || known.stamp.own == own) && files.isFile(known.path) && holds(known.stamp)

    private fun holds(stamp: Stamp): Boolean = stamp.times.all { (dir, at) -> files.modified(dir) == at }

    private fun stampOf(tree: Path, own: String?): Map<Path, Long?> =
        listOfNotNull(tree, own?.let(tree::resolve)).associateWith(files::modified)

    /** Each projects tree once, in root order: the symlinked heads' trees resolve to the vanilla one and are dropped. */
    private fun trees(roots: List<Path>): List<Path> {
        val walked = HashSet<Path>()
        return roots.map { it.resolve(Keys.PROJECTS) }.filter { walked.add(files.realPath(it)) }
    }

    private fun ownDirectory(trees: List<Path>, own: String, sessionId: String): Hit? =
        trees.withIndex().firstNotNullOfOrNull { (index, tree) ->
            tree.resolve(own).resolve("$sessionId.jsonl").takeIf(files::isFile)?.let { Hit(index, it) }
        }

    private fun walk(trees: List<Path>, sessionId: String): Hit? = trees.withIndex().asSequence()
        .flatMap { (index, tree) -> candidates(index, tree, sessionId) }
        .firstOrNull { files.isFile(it.path) }

    /** Where [sessionId]'s transcript would be in each project directory of [tree], listed when the walk reaches it. */
    private fun candidates(index: Int, tree: Path, sessionId: String): Sequence<Hit> =
        files.directories(tree).asSequence().map { Hit(index, it.resolve("$sessionId.jsonl")) }

    /** The [search] stand-in for a remembered miss: nothing was found, and no tree moved to say a walk would. */
    private val noHit = Hit(-1, Path.of(""))

    /** A bounded map, least recently used first out, safe across concurrent Sessions requests. */
    private class Remembered<K : Any, V : Any> {
        private val entries = object : LinkedHashMap<K, V>(REMEMBERED, LOAD, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > REMEMBERED
        }

        operator fun get(key: K): V? = synchronized(entries) { entries[key] }

        operator fun set(key: K, value: V) {
            synchronized(entries) { entries[key] = value }
        }

        fun remove(key: K) {
            synchronized(entries) { entries.remove(key) }
        }
    }
}

// why: the JDK's default load factor; LinkedHashMap takes access order only through the constructor that also
// asks for it.
private const val LOAD = 0.75f
