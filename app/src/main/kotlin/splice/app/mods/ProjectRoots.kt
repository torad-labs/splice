package splice.app.mods

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.io.PathProbe
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale

// why: git pointer and commondir files are tiny; a bound keeps a malformed checkout from reading more.
private const val GIT_FILE_BYTES = 4_096
private const val GIT_DIR_PREFIX = "gitdir:"

// why: a project name plus repo slug must stay a readable Desktop connector label.
private const val MAX_SLUG = 32

// why: legacy project names end in an 8-hex SHA-256 tag; a folder slug like one gets a repo- prefix.
private const val LEGACY_TAG_LENGTH = 8

/** Resolves a linked git worktree to its main checkout, and gives a checkout a readable folder slug. */
internal class ProjectRoots {
    fun canonical(root: Path): Path {
        val real = PathProbe.real(root)
        val main = mainCheckout(real) ?: return real
        if (main == real || !Files.isDirectory(main.resolve(".git"), NOFOLLOW_LINKS)) return real
        return PathProbe.resolved(main) ?: real
    }

    fun slug(root: Path): String {
        val raw = PathProbe.real(root).fileName?.toString().orEmpty().lowercase(Locale.ROOT)
        val base = raw.map { char -> if (isSlugChar(char)) char else ' ' }
            .joinToString("")
            .split(' ')
            .filter(String::isNotEmpty)
            .joinToString("-")
            .take(MAX_SLUG)
            .trimEnd('-')
        val clean = when {
            base.isEmpty() -> "project"
            base[0] !in 'a'..'z' || looksLikeLegacyTag(base) -> "repo-$base"
            else -> base
        }
        return clean.take(MAX_SLUG).trimEnd('-').ifEmpty { "project" }
    }

    private fun isSlugChar(char: Char): Boolean = char in 'a'..'z' || char in '0'..'9'

    /** The main checkout a linked worktree's `.git` file and its gitdir's `commondir` point at, when they do. */
    private fun mainCheckout(real: Path): Path? {
        val gitDir = linkedGitDir(real) ?: return null
        val common = text(gitDir.resolve("commondir"), GIT_FILE_BYTES)?.trim().orEmpty()
        if (common.isEmpty()) return null
        val commonDir = pathFrom(gitDir, common) ?: return null
        return commonDir.takeIf { it.fileName?.toString() == ".git" }?.parent
    }

    /** The gitdir named by [real]'s `.git` file; null for a main checkout (where `.git` is a directory). */
    private fun linkedGitDir(real: Path): Path? {
        val pointer = text(real.resolve(".git"), GIT_FILE_BYTES)?.lineSequence()?.firstOrNull()?.trim()
        if (pointer == null || !pointer.startsWith(GIT_DIR_PREFIX)) return null
        val spelled = pointer.removePrefix(GIT_DIR_PREFIX).trim()
        return spelled.takeIf { it.isNotEmpty() }?.let { pathFrom(real, it) }
    }

    /** An 8-character hex slug would read back as a pre-clean project hash tag, so it gets a readable prefix. */
    private fun looksLikeLegacyTag(slug: String): Boolean =
        slug.length == LEGACY_TAG_LENGTH && slug.all { it in '0'..'9' || it in 'a'..'f' }

    private fun text(file: Path, limit: Int): String? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        return Cancellables.runCatchingBestEffort {
            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                input.readNBytes(limit + 1).takeIf { it.size <= limit }
                    ?.toString(StandardCharsets.UTF_8)
            }
        }.onFailure { HandledFailures.record("mods.project.root_read", it) }.getOrNull()
    }

    private fun pathFrom(base: Path, raw: String): Path? {
        val path = PathProbe.spelled(raw) ?: return null
        return if (path.isAbsolute) path.normalize() else base.resolve(path).normalize()
    }
}
