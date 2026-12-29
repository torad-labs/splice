// Safe, bounded, read-only workspace scanner: lists top-level layout, walks confined directories up to depth/file/time
// limits, and ranks workspace-relative paths matching non-stopword terms from the session's first user message.
package splice.modes.gather

import splice.core.util.HandledFailures
import splice.core.util.MonoClock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.streams.asSequence

/** why: terms shorter than 3 characters (like "to" or "in") create noisy path matches across every source tree. */
private const val MIN_TERM_LEN = 3

/** why: 24 prompt terms capture key identifiers from the opening prompt while bounding per-path scoring cost. */
private const val MAX_PROMPT_TERMS = 24

/** why: matching a file's own basename is a stronger signal than matching a parent directory name. */
private const val BASENAME_MATCH_WEIGHT = 3

/** why: matching an ancestor directory segment contributes signal without outweighing an exact filename match. */
private const val PATH_MATCH_WEIGHT = 1

private val TERM_SPLIT = Regex("[^A-Za-z0-9_.-]+")

private val STOPWORDS = setOf(
    "the", "and", "for", "with", "that", "this", "from", "have", "what", "when", "where", "which", "into", "about",
    "your", "please", "could", "would", "should", "make", "just", "some", "more", "than", "then", "also", "only",
    "help", "need", "want", "check", "look", "find", "show", "file", "files", "code", "work", "using", "there",
)

/** Raw scan findings from a workspace root. */
internal data class WorkspaceScan(
    val projectName: String,
    val git: GitSummary?,
    val topLevel: List<String>,
    val manifests: List<NamedSummary>,
    val docs: List<NamedSummary>,
    val matchedPaths: List<String>,
    val metrics: Metrics,
) {
    internal data class Metrics(val filesScanned: Int, val elapsedMs: Long)

    fun hasSignal(): Boolean =
        git?.format() != null || topLevel.isNotEmpty() || manifests.isNotEmpty() || docs.isNotEmpty()
}

/** Performs one bounded, read-only scan of [root] tailored to [promptText]. */
internal class GatherScanner(
    private val policy: GatherPolicy = GatherPolicy(),
    private val git: GatherGit = GatherGit(policy),
    private val manifests: GatherManifests = GatherManifests(policy),
) {
    fun scan(root: Path, promptText: String): WorkspaceScan {
        val startedMs = MonoClock.nowMs()
        val deadlineMs = startedMs + MAX_SCAN_MS
        val topLevel = listTopLevel(root, deadlineMs)
        val gitSummary = git.inspect(root)
        val manifestSummaries = manifests.manifests(root)
        val docSummaries = manifests.docs(root)
        val walk = walkFiles(root, deadlineMs)
        val matched = matchPromptPaths(walk.paths, promptText)
        val elapsedMs = (MonoClock.nowMs() - startedMs).coerceAtLeast(0L)
        return WorkspaceScan(
            projectName = root.fileName?.toString().orEmpty().ifEmpty { "workspace" },
            git = gitSummary,
            topLevel = topLevel,
            manifests = manifestSummaries,
            docs = docSummaries,
            matchedPaths = matched,
            metrics = WorkspaceScan.Metrics(filesScanned = walk.visited, elapsedMs = elapsedMs),
        )
    }

    private fun listTopLevel(root: Path, deadlineMs: Long): List<String> {
        val entries = listChildren(root, deadlineMs).mapNotNull { child -> formatTopEntry(root, child) }
        return entries.sortedWith(compareBy<String>({ !it.endsWith("/") }, { it })).take(MAX_TOP_LEVEL_ENTRIES)
    }

    private fun formatTopEntry(root: Path, child: Path): String? {
        val name = child.fileName?.toString() ?: return null
        val allowed = !policy.skipDir(name) && !policy.isSensitiveName(name)
        val real = if (allowed) policy.shownPath(root, child) else null
        return when {
            real == null -> null
            Files.isDirectory(real) -> "$name/"
            Files.isRegularFile(real) -> name
            else -> null
        }
    }

    private fun walkFiles(root: Path, deadlineMs: Long): WalkState {
        val state = WalkState(deadlineMs)
        state.seenDirs.add(root)
        walkDir(root, root, 0, state)
        return state
    }

    private fun walkDir(root: Path, dir: Path, depth: Int, state: WalkState) {
        if (depth >= MAX_WALK_DEPTH || state.stopped()) return
        for (child in listChildren(dir, state.deadlineMs)) {
            if (state.stopped()) break
            visitChild(root, child, depth, state)
        }
    }

    private fun visitChild(root: Path, child: Path, depth: Int, state: WalkState) {
        val name = child.fileName?.toString() ?: return
        if (policy.isSensitiveName(name)) return
        val real = policy.shownPath(root, child) ?: return
        if (Files.isDirectory(real)) {
            if (!policy.skipDir(name) && state.seenDirs.add(real)) {
                walkDir(root, real, depth + 1, state)
            }
        } else if (Files.isRegularFile(real)) {
            state.visited++
            if (listOf(name, real.fileName.toString()).none(policy::isBinaryName)) {
                state.paths.add(root.relativize(child).toString().replace('\\', '/'))
            }
        }
    }

    /** The entries of [dir] by name, of at most as many as a whole scan visits, read no later than [deadlineMs]. */
    private fun listChildren(dir: Path, deadlineMs: Long): List<Path> = try {
        Files.list(dir).use { stream ->
            stream.asSequence()
                .take(MAX_FILES_VISITED)
                .takeWhile { MonoClock.nowMs() < deadlineMs }
                .sortedBy { it.fileName?.toString().orEmpty() }
                .toList()
        }
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.scanner.listChildrenIo", failure)
        emptyList()
    } catch (failure: SecurityException) {
        HandledFailures.record("modes.gather.scanner.listChildrenSecurity", failure)
        emptyList()
    }

    private fun matchPromptPaths(paths: List<String>, promptText: String): List<String> {
        val terms = extractTerms(promptText)
        if (terms.isEmpty() || paths.isEmpty()) return emptyList()
        return paths
            .mapNotNull { rel -> scorePath(rel, terms).takeIf { it > 0 }?.let { rel to it } }
            .sortedWith(
                compareByDescending<Pair<String, Int>> { it.second }
                    .thenBy { it.first.length }
                    .thenBy { it.first },
            )
            .take(MAX_PROMPT_MATCHES)
            .map { it.first }
    }

    private fun extractTerms(promptText: String): List<String> = TERM_SPLIT.split(promptText.lowercase())
        .asSequence()
        .map { it.trim('.', '-', '_') }
        .filter { it.length >= MIN_TERM_LEN && it !in STOPWORDS }
        .distinct()
        .take(MAX_PROMPT_TERMS)
        .toList()

    private fun scorePath(rel: String, terms: List<String>): Int {
        val lower = rel.lowercase()
        val base = lower.substringAfterLast('/')
        var score = 0
        for (term in terms) {
            if (term in base) {
                score += BASENAME_MATCH_WEIGHT
            } else if (term in lower) {
                score += PATH_MATCH_WEIGHT
            }
        }
        return score
    }

    private class WalkState(val deadlineMs: Long) {
        val seenDirs: MutableSet<Path> = HashSet()
        val paths: MutableList<String> = ArrayList()
        var visited: Int = 0

        fun stopped(): Boolean = visited >= MAX_FILES_VISITED || MonoClock.nowMs() >= deadlineMs
    }
}
