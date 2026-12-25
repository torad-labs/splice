// Read-only git metadata for the gather orientation brief: reads .git/HEAD and ref files directly (never .git/config)
// and runs a strictly bounded, optional `git status --porcelain=v1` for a clean/dirty summary.
package splice.modes.gather

import splice.core.process.ProcessTree
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** why: 800 ms bounds the optional git status check so a slow repo never crowds the 5-second hook budget. */
private const val GIT_STATUS_TIMEOUT_MS = 800L

/** why: 12 hex chars uniquely identify a commit in a compact orientation line. */
private const val SHORT_SHA_LEN = 12

/** why: 8 KiB caps git ref and HEAD file reads against corrupt or adversarial files. */
private const val MAX_REF_BYTES = 8_192

/** why: git status --porcelain=v1 lines begin with two status columns plus one space before the path. */
private const val PORCELAIN_PREFIX_LEN = 3

private const val REF_PREFIX = "ref: "
private const val HEADS_PREFIX = "refs/heads/"
private const val GITDIR_PREFIX = "gitdir:"

/** Compact git summary for a workspace root. */
internal data class GitSummary(
    val branch: String?,
    val headSha: String?,
    val dirtySummary: String?,
) {
    fun format(): String? {
        val headPart = when {
            branch != null && headSha != null -> "branch $branch ($headSha)"
            branch != null -> "branch $branch"
            headSha != null -> "detached HEAD ($headSha)"
            else -> null
        } ?: return null
        return if (dirtySummary != null) "$headPart, $dirtySummary" else headPart
    }
}

/** Reads branch, HEAD SHA, and optional dirty summary without ever reading `.git/config`. */
internal class GatherGit(private val policy: GatherPolicy, private val program: String = "git") {
    fun inspect(root: Path): GitSummary? {
        val gitDir = resolveGitDir(root) ?: return null
        val headText = readSmall(gitDir.resolve("HEAD"))?.trim() ?: return null
        val branch = if (headText.startsWith(REF_PREFIX)) {
            headText.removePrefix(REF_PREFIX).trim().removePrefix(HEADS_PREFIX)
        } else {
            null
        }
        return GitSummary(branch, resolveSha(gitDir, headText), dirtySummary(root))
    }

    private fun resolveGitDir(root: Path): Path? {
        val dotGit = root.resolve(".git")
        return when {
            Files.isDirectory(dotGit) -> policy.confinedPath(root, dotGit)
            Files.isRegularFile(dotGit) -> {
                val line = readSmall(dotGit)?.lineSequence()?.firstOrNull()?.trim().orEmpty()
                val raw = if (line.startsWith(GITDIR_PREFIX)) line.removePrefix(GITDIR_PREFIX).trim() else ""
                raw.takeIf(String::isNotEmpty)?.let { resolveExistingDir(root, it) }
            }
            else -> null
        }
    }

    private fun resolveSha(gitDir: Path, headText: String): String? {
        if (!headText.startsWith(REF_PREFIX)) return shortHex(headText)
        val refPath = headText.removePrefix(REF_PREFIX).trim()
        if (refPath.contains("..")) return null
        val commonText = readSmall(gitDir.resolve("commondir"))?.trim()?.takeIf(String::isNotEmpty)
        val commonDir = commonText?.let { resolveExistingDir(gitDir, it) }
        val direct = readSmall(gitDir.resolve(refPath))?.trim()?.let(::shortHex)
        val common = commonDir?.let { readSmall(it.resolve(refPath))?.trim()?.let(::shortHex) }
        return direct ?: common ?: packedRef(commonDir ?: gitDir, refPath)
    }

    private fun resolveExistingDir(base: Path, relativeOrAbs: String): Path? = try {
        val target = base.resolve(relativeOrAbs).normalize()
        if (Files.isDirectory(target)) target.toRealPath() else null
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.git.resolveDirIo", failure)
        null
    } catch (failure: InvalidPathException) {
        HandledFailures.record("modes.gather.git.resolveDirPath", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("modes.gather.git.resolveDirSecurity", failure)
        null
    }

    private fun packedRef(dir: Path, refPath: String): String? {
        val packed = dir.resolve("packed-refs")
        if (!Files.isRegularFile(packed)) return null
        return try {
            Files.newBufferedReader(packed).use { reader -> scanPackedRefs(reader, refPath) }
        } catch (failure: IOException) {
            HandledFailures.record("modes.gather.git.readPackedRefs", failure)
            null
        }
    }

    private fun scanPackedRefs(reader: java.io.BufferedReader, refPath: String): String? {
        var line = reader.readLine()
        var count = 0
        var matched: String? = null
        while (line != null && matched == null) {
            if (++count > MAX_FILES_VISITED) break
            if (!line.startsWith("#") && !line.startsWith("^")) {
                val parts = line.trim().split(' ', limit = 2)
                if (parts.size == 2 && parts[1] == refPath) matched = shortHex(parts[0])
            }
            line = reader.readLine()
        }
        return matched
    }

    private fun dirtySummary(root: Path): String? {
        val process = try {
            val builder = ProcessBuilder(
                program,
                "-C",
                root.toString(),
                "status",
                "--porcelain=v1",
                "--untracked-files=normal",
            )
            builder.environment()["GIT_OPTIONAL_LOCKS"] = "0"
            builder.environment()["GIT_TERMINAL_PROMPT"] = "0"
            builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            builder.start()
        } catch (failure: IOException) {
            HandledFailures.record("modes.gather.git.startStatusIo", failure)
            null
        } catch (failure: SecurityException) {
            HandledFailures.record("modes.gather.git.startStatusSecurity", failure)
            null
        } ?: return null
        return statusLines(process)?.let(::summarizePorcelain)
    }

    /** The status git printed, or null when git fails or is still running after [GIT_STATUS_TIMEOUT_MS]. */
    private fun statusLines(process: Process): List<String>? {
        val status = FutureTask<List<String>?> {
            val lines = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
            lines.takeIf { process.waitFor() == 0 }
        }
        Thread.ofVirtual().start(status)
        return try {
            status.get(GIT_STATUS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            HandledFailures.record("modes.gather.git.statusTimeout", failure)
            null
        } catch (failure: ExecutionException) {
            HandledFailures.record("modes.gather.git.readStatus", failure)
            null
        } catch (interrupted: InterruptedException) {
            HandledFailures.record("modes.gather.git.readStatusInterrupted", interrupted)
            null
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
        }
    }

    private fun summarizePorcelain(lines: List<String>): String {
        val visible = lines.filter { line ->
            val path = line.drop(PORCELAIN_PREFIX_LEN).trim()
            val fileName = path.substringAfterLast('/')
            line.length >= PORCELAIN_PREFIX_LEN && !policy.isSensitiveName(fileName)
        }
        if (visible.isEmpty()) return "clean"
        val untracked = visible.count { it.startsWith("??") }
        val changed = visible.size - untracked
        val parts = buildList {
            if (changed > 0) add("$changed changed")
            if (untracked > 0) add("$untracked untracked")
        }
        return "dirty (${parts.joinToString(", ")})"
    }

    private fun readSmall(path: Path): String? = try {
        if (Files.isRegularFile(path)) {
            Files.newInputStream(path).use { it.readNBytes(MAX_REF_BYTES).decodeToString() }
        } else {
            null
        }
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.git.readSmallIo", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("modes.gather.git.readSmallSecurity", failure)
        null
    }

    private fun shortHex(value: String): String? {
        val trimmed = value.trim()
        val prefix = trimmed.takeIf { it.length >= SHORT_SHA_LEN }?.take(SHORT_SHA_LEN)
        return prefix?.takeIf { it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' } }
    }
}
