// Bounds and safety filters for the workspace gatherer: confines reads strictly inside the canonical workspace root,
// skips symlinks pointing outside, skips secret/credential files and binary artifacts, and caps size and scan time.
package splice.modes.gather

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** why: ellipsis suffix occupies 3 characters when truncating long single-line excerpts. */
private const val LINE_TRUNCATION_SUFFIX = "..."

/** why: 6 KiB keeps the first-turn orientation brief compact so it adds signal without crowding the context window. */
internal const val MAX_BRIEF_BYTES = 6_144

/** why: 16 KiB per inspected file is enough for manifests and doc headings while preventing huge reads. */
internal const val MAX_FILE_READ_BYTES = 16_384

/** why: depth 4 reaches source modules and entry points without descending deep generated directory trees. */
internal const val MAX_WALK_DEPTH = 4

/** why: 1500 entries bounds worst-case directory walks on large monorepos well inside the hook time budget. */
internal const val MAX_FILES_VISITED = 1_500

/** why: 1.5 seconds leaves wide margin under the 5-second session_start timeout so gather never stalls a turn. */
internal const val MAX_SCAN_MS = 1_500L

/** why: 30 top-level entries summarizes the project layout without flooding the brief on crowded roots. */
internal const val MAX_TOP_LEVEL_ENTRIES = 30

/** why: 12 matched paths gives high-signal file pointers without turning the brief into a full file listing. */
internal const val MAX_PROMPT_MATCHES = 12

/** why: 8 headings per doc captures the table of contents while keeping each doc line compact. */
internal const val MAX_DOC_HEADINGS = 8

/** why: 120 characters keeps any single heading or manifest summary line readable and bounded. */
internal const val MAX_LINE_CHARS = 120

/** why: 512 bytes is enough to detect NUL bytes in binary files without reading the entire buffer. */
internal const val BINARY_PROBE_BYTES = 512

private val SKIP_DIRS = setOf(
    ".git",
    "node_modules",
    ".gradle",
    "build",
    "dist",
    "target",
    "out",
    ".venv",
    "venv",
    "__pycache__",
    ".idea",
    ".vscode",
    ".next",
    ".nuxt",
    ".cache",
    "vendor",
    ".terraform",
    ".direnv",
    ".aws",
    ".ssh",
    ".gnupg",
    ".hg",
    ".svn",
)

private val SENSITIVE_EXACT = setOf(
    ".env",
    ".npmrc",
    ".pypirc",
    ".netrc",
    ".htpasswd",
    "shadow",
    "passwd",
    "id_rsa",
    "id_ed25519",
    "id_ecdsa",
    "id_dsa",
)

private val SENSITIVE_EXTS = setOf(
    "pem",
    "key",
    "p12",
    "pfx",
    "jks",
    "keystore",
    "crt",
    "der",
    "kdbx",
    "sqlite",
    "db",
    "env",
)

private val SENSITIVE_SUBSTRINGS = listOf(
    "secret",
    "credential",
    "token",
    "private_key",
    "privatekey",
    "id_rsa",
    "id_ed25519",
    "id_ecdsa",
)

private val BINARY_EXTS = setOf(
    "png",
    "jpg",
    "jpeg",
    "gif",
    "webp",
    "bmp",
    "ico",
    "pdf",
    "zip",
    "tar",
    "gz",
    "tgz",
    "bz2",
    "xz",
    "7z",
    "jar",
    "war",
    "class",
    "wasm",
    "so",
    "dylib",
    "dll",
    "exe",
    "bin",
    "woff",
    "woff2",
    "ttf",
    "otf",
    "eot",
    "mp4",
    "mp3",
    "mov",
    "avi",
    "wav",
    "lock",
)

/** Safety checks enforced on every path touched during a workspace scan. */
internal class GatherPolicy {
    /** Returns the canonical workspace root when [folder] is an existing readable directory, else null. */
    fun canonicalRoot(folder: String?): Path? {
        if (folder.isNullOrBlank()) return null
        return try {
            val path = Path.of(folder)
            if (Files.isDirectory(path)) path.toRealPath() else null
        } catch (failure: IOException) {
            HandledFailures.record("modes.gather.policy.canonicalRootIo", failure)
            null
        } catch (failure: InvalidPathException) {
            HandledFailures.record("modes.gather.policy.canonicalRootPath", failure)
            null
        } catch (failure: SecurityException) {
            HandledFailures.record("modes.gather.policy.canonicalRootSecurity", failure)
            null
        }
    }

    /** Resolves [candidate] and returns its canonical path ONLY when it lies strictly inside [root]. A link whose
     *  target is missing is ordinary in a workspace: it is skipped. */
    fun confinedPath(root: Path, candidate: Path): Path? = try {
        if (Files.notExists(candidate)) null else candidate.toRealPath().takeIf { it.startsWith(root) }
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.policy.confinedPathIo", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("modes.gather.policy.confinedPathSecurity", failure)
        null
    }

    /** The canonical path of [candidate] when the brief may show it: inside [root], with no secret or skipped directory
     *  behind a harmless link name. */
    fun shownPath(root: Path, candidate: Path): Path? = confinedPath(root, candidate)?.takeIf { real ->
        val parts = root.relativize(real).map(Path::toString)
        val folders = if (Files.isDirectory(real)) parts else parts.dropLast(1)
        parts.none(::isSensitiveName) && folders.none(::skipDir)
    }

    /** True when [name] is a build, VCS, dependency, or secret directory that must not be walked. */
    fun skipDir(name: String): Boolean {
        val lower = name.lowercase()
        return lower in SKIP_DIRS || lower.startsWith(".env")
    }

    /** True when [name] matches a secret, credential, key, or `.env` file that must never be read or listed. */
    fun isSensitiveName(name: String): Boolean {
        val lower = name.lowercase()
        if (lower in SENSITIVE_EXACT || lower.startsWith(".env")) return true
        val ext = lower.substringAfterLast('.', "")
        if (ext.isNotEmpty() && ext in SENSITIVE_EXTS) return true
        return SENSITIVE_SUBSTRINGS.any { it in lower }
    }

    /** True when [name] has a known binary or large lockfile extension. */
    fun isBinaryName(name: String): Boolean {
        val ext = name.lowercase().substringAfterLast('.', "")
        return ext.isNotEmpty() && ext in BINARY_EXTS
    }

    /** Reads up to [MAX_FILE_READ_BYTES] of UTF-8 text from a confined regular non-binary file, or null. */
    fun readBoundedText(root: Path, path: Path): String? {
        val name = path.fileName?.toString()
        val readable = name != null && !isSensitiveName(name)
        val real = if (readable && !isBinaryName(name)) {
            shownPath(root, path)?.takeIf { Files.isRegularFile(it) && !isBinaryName(it.fileName.toString()) }
        } else {
            null
        }
        return real?.let(::readNonBinary)
    }

    /** Collapses newlines and trims [text] to at most [MAX_LINE_CHARS] characters. */
    fun oneLine(text: String): String {
        val clean = text.replace('\r', ' ').replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        return if (clean.length <= MAX_LINE_CHARS) {
            clean
        } else {
            clean.take(MAX_LINE_CHARS - LINE_TRUNCATION_SUFFIX.length).trimEnd() + LINE_TRUNCATION_SUFFIX
        }
    }

    private fun readNonBinary(real: Path): String? = try {
        val bytes = Files.newInputStream(real).use { stream ->
            stream.readNBytes(MAX_FILE_READ_BYTES)
        }
        if (looksBinary(bytes)) null else bytes.decodeToString()
    } catch (failure: IOException) {
        HandledFailures.record("modes.gather.policy.readNonBinaryIo", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("modes.gather.policy.readNonBinarySecurity", failure)
        null
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, BINARY_PROBE_BYTES)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }
}
