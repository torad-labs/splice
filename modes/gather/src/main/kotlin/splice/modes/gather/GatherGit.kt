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

/** why: 256 KiB of packed-refs holds a few thousand refs, and stops a file that is one endless line. */
private const val MAX_PACKED_REFS_BYTES = 262_144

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
        val headText = readSmall(gitDir, "HEAD")?.trim() ?: return null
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
                val line = readSmall(root, ".git")?.lineSequence()?.firstOrNull()?.trim().orEmpty()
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
        val commonText = readSmall(gitDir, "commondir")?.trim()?.takeIf(String::isNotEmpty)
        val commonDir = commonText?.let { resolveExistingDir(gitDir, it) }
        val direct = readSmall(gitDir, refPath)?.trim()?.let(::shortHex)
        val common = commonDir?.let { readSmall(it, refPath)?.trim()?.let(::shortHex) }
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

    /** The commit packed-refs gives [refPath]. A line the read stopped inside is not whole, so it is left out. */
    private fun packedRef(dir: Path, refPath: String): String? =
        readSmall(dir, "packed-refs", MAX_PACKED_REFS_BYTES)
            ?.substringBeforeLast('\n', "")
            ?.lineSequence()
            ?.filterNot { it.startsWith("#") || it.startsWith("^") }
            ?.map { it.trim().split(' ', limit = 2) }
            ?.firstOrNull { it.size == 2 && it[1] == refPath }
            ?.let { shortHex(it[0]) }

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
        return statusSummary(process)
    }

    /** The status git printed, summed up, or null when git fails or still runs after [GIT_STATUS_TIMEOUT_MS]. */
    private fun statusSummary(process: Process): String? {
        val status = FutureTask<String?> {
            val summary = process.inputStream.bufferedReader(Charsets.UTF_8).useLines(::summarizePorcelain)
            summary.takeIf { process.waitFor() == 0 }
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

    /** Counts [lines] as they come, so a status of any length is never held whole. */
    private fun summarizePorcelain(lines: Sequence<String>): String {
        var untracked = 0
        var changed = 0
        for (line in lines) {
            val fileName = line.drop(PORCELAIN_PREFIX_LEN).trim().substringAfterLast('/')
            val visible = line.length >= PORCELAIN_PREFIX_LEN && !policy.isSensitiveName(fileName)
            when {
                !visible -> Unit
                line.startsWith("??") -> untracked++
                else -> changed++
            }
        }
        if (changed + untracked == 0) return "clean"
        val parts = buildList {
            if (changed > 0) add("$changed changed")
            if (untracked > 0) add("$untracked untracked")
        }
        return "dirty (${parts.joinToString(", ")})"
    }

    private fun readSmall(dir: Path, file: String, maxBytes: Int = MAX_REF_BYTES): String? = try {
        val path = dir.resolve(file)
        if (Files.isRegularFile(path)) {
            Files.newInputStream(path).use { it.readNBytes(maxBytes).decodeToString() }
        } else {
            null
        }
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.git.readSmallIo", failure)
        null
    } catch (failure: InvalidPathException) {
        HandledFailures.record("modes.gather.git.readSmallPath", failure)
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
