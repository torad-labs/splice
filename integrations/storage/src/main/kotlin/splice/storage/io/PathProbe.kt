// NEW: the filesystem questions whose complete answer to "it cannot be read" is "nothing there". Each names the
// failures it takes for that answer: IOException from the filesystem, UncheckedIOException from a listing that fails
// part-way, InvalidPathException from text no path can spell. Anything else, and cancellation, still propagates.
// Callers that must tell absent from unreadable ask the filesystem directly instead.
package splice.storage.io

import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** What [PathProbe.resolution] found. */
public sealed class PathResolution {
    public data class Found(public val path: Path) : PathResolution()

    public data object Absent : PathResolution()

    public data class Failed(public val failure: IOException) : PathResolution()
}

public object PathProbe {
    /** [path] with its links resolved; null when it is absent or unreadable. */
    public fun resolved(path: Path): Path? {
        if (!Files.exists(path)) return null
        return try {
            path.toRealPath()
        } catch (failure: IOException) {
            HandledFailures.record("path_probe.resolved", failure)
            null
        }
    }

    /** [path] with its links resolved, or what kept that from an answer: absence apart from any other failure. */
    public fun resolution(path: Path): PathResolution = try {
        PathResolution.Found(path.toRealPath())
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("path_probe.resolution_absent", failure, LogSink {})
        PathResolution.Absent
    } catch (failure: IOException) {
        PathResolution.Failed(failure)
    }

    /** Where [path] is or would be: every link on the way resolved as far as the path exists, the rest as written. Two
     *  paths that reach one folder, through a link or not, are equal here. */
    public fun real(path: Path): Path {
        // Not normalized first: a `..` after a link leads up from where the link points.
        val absolute = path.toAbsolutePath()
        var base: Path? = absolute
        while (base != null) {
            val rest = absolute.drop(base.nameCount)
            resolved(base)?.let { found -> return rest.fold(found) { at, name -> at.resolve(name) }.normalize() }
            base = base.parent
        }
        return absolute.normalize()
    }

    /** Where [path] is or would land, following even dangling links before interpreting `..`.
     *  Null when link expansion does not terminate. */
    public fun throughLinks(path: Path): Path? = resolved(path) ?: walkLinks(path.toAbsolutePath())

    /** The entry named by [path], with its parent resolved but the final link left alone. */
    public fun realEntry(path: Path): Path? {
        val absolute = path.toAbsolutePath()
        val parent = absolute.parent ?: return absolute
        return throughLinks(parent)?.resolve(absolute.fileName)
    }

    private fun walkLinks(absolute: Path): Path? {
        val pending = ArrayDeque(absolute.toList())
        var at = checkNotNull(absolute.root)
        var links = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            val next = at.resolve(part)
            val target = if (part.toString() == "." || part.toString() == "..") null else linkTarget(next)
            if (target == null) {
                // Only this step is normalized; links in preceding components have already been followed.
                at = next.normalize()
            } else {
                if (++links > MAX_PATH_LINKS) return null
                at = target.root ?: at
                target.toList().asReversed().forEach(pending::addFirst)
            }
        }
        return at
    }

    // why: match the Linux path lookup limit so an unresolved link loop cannot hang a profile launch.
    private const val MAX_PATH_LINKS = 40

    /** [raw] as a path; null for text the filesystem cannot spell (a NUL byte). */
    public fun spelled(raw: String): Path? = try {
        Path.of(raw)
    } catch (failure: InvalidPathException) {
        HandledFailures.record("path_probe.spelled", failure)
        null
    }

    /** Where the link at [link] points; null when it is absent, unreadable, or not a link. */
    public fun linkTarget(link: Path): Path? {
        if (!Files.isSymbolicLink(link)) return null
        return try {
            Files.readSymbolicLink(link)
        } catch (failure: IOException) {
            HandledFailures.record("path_probe.link_target", failure)
            null
        }
    }

    /** The whole text of [file]; null when it cannot be read. */
    public fun text(file: Path): String? {
        if (!Files.exists(file)) return null
        return try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("path_probe.text", failure)
            null
        }
    }

    /** The entries of [dir]; empty when it is absent or unreadable, including when it fails while being listed. */
    public fun entries(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return try {
            Files.list(dir).use { it.toList() }
        } catch (failure: IOException) {
            HandledFailures.record("path_probe.entries", failure)
            emptyList()
        } catch (failure: UncheckedIOException) {
            HandledFailures.record("path_probe.entries_iter", failure)
            emptyList()
        }
    }

    /** When [path] last changed; null when it does not exist or cannot be read. */
    public fun modified(path: Path): FileTime? {
        if (!Files.exists(path)) return null
        return try {
            Files.getLastModifiedTime(path)
        } catch (failure: IOException) {
            HandledFailures.record("path_probe.modified", failure)
            null
        }
    }
}
