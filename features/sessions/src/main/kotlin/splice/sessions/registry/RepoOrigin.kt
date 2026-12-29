// NEW: V4-444 — cached credential-free git origins for the sessions and projects wire.
package splice.sessions.registry

import splice.core.util.HandledFailures
import splice.storage.io.FileIdentity
import splice.storage.io.FileStat
import splice.storage.io.PathProbe
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

// why: match RepoResolver's bound so polling many sessions cannot retain unbounded roots.
private const val ORIGIN_CACHE_LIMIT = 64

// why: local git metadata is bounded to 1 MiB; a larger file is not read into a polling route.
private const val MAX_CONFIG_BYTES = 1_048_576L
private val ORIGIN_SECTION = Regex("""^\[(?i:remote)\s+"origin"\]\s*(?:[#;].*)?$""")
private val ORIGIN_URL = Regex("""^(?i:url)\s*=\s*(.*)$""")
private data class OriginStamp(val key: FileIdentity?, val bytes: Long, val modified: Long)
private data class CachedOrigin(val stamp: OriginStamp, val remote: String?)

/** Reads only the known root's local git config. The cache holds sanitized values, never a URL's
 *  userinfo, query or fragment. */
internal object RepoOrigin {
    private val cache = LinkedHashMap<Path, CachedOrigin>()

    fun of(root: String): String? =
        // An absent or unreadable local origin is omitted from the wire; neither the config nor exception text
        // is exposed.
        try {
            PathProbe.spelled(root)?.let(::read)
        } catch (failure: IOException) {
            HandledFailures.record("repo_origin.read", failure)
            null
        }

    private fun read(root: Path): String? {
        val config = configAt(root) ?: return null
        if (!Files.isRegularFile(config)) return null
        val attrs = FileStat(config, "size,lastModifiedTime")
        val stamp = OriginStamp(
            attrs.identity,
            attrs["size"] as Long,
            (attrs["lastModifiedTime"] as FileTime).toMillis(),
        )
        synchronized(cache) { cache[config]?.takeIf { it.stamp == stamp }?.let { return it.remote } }
        val remote = if (stamp.bytes <= MAX_CONFIG_BYTES) origin(Files.readAllLines(config)) else null
        synchronized(cache) {
            cache[config] = CachedOrigin(stamp, remote)
            while (cache.size > ORIGIN_CACHE_LIMIT) cache.remove(cache.keys.first())
        }
        return remote
    }

    /** The config that names [root]'s origin, or null when a pointer on the way to it cannot be used. */
    private fun configAt(root: Path): Path? {
        val dotGit = root.resolve(".git")
        if (!Files.isRegularFile(dotGit)) return dotGit.resolve("config")
        val git = pointed(dotGit, "gitdir:", root) ?: return null
        val common = git.resolve("commondir")
        val shared = if (Files.isRegularFile(common)) pointed(common, "", git) else git
        return shared?.resolve("config")
    }

    /** The folder the git [pointer] file names after [prefix], from [base]; null when the file is larger than any git
     *  metadata splice reads, or names no path. */
    private fun pointed(pointer: Path, prefix: String, base: Path): Path? {
        if (Files.size(pointer) > MAX_CONFIG_BYTES) return null
        val named = PathProbe.spelled(Files.readString(pointer).trim().removePrefix(prefix).trim()) ?: return null
        return base.resolve(named).normalize()
    }

    private fun origin(lines: List<String>): String? {
        var inOrigin = false
        var remote: String? = null
        for (line in lines) {
            val value = line.trim()
            if (value.startsWith("[")) {
                inOrigin = ORIGIN_SECTION.matches(value)
            } else if (inOrigin) {
                ORIGIN_URL.matchEntire(value)?.groupValues?.get(1)?.let { remote = sanitized(unquote(it)) }
            }
        }
        return remote
    }

    private fun unquote(raw: String): String = buildString {
        var quoted = false
        var escaped = false
        for (char in raw) {
            when {
                escaped -> {
                    append(unescaped(char))
                    escaped = false
                }
                char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                !quoted && char in "#;" -> break
                else -> append(char)
            }
        }
    }.trim()

    private fun unescaped(char: Char): Char = when (char) {
        'n' -> '\n'
        't' -> '\t'
        'b' -> '\b'
        else -> char
    }

    private fun sanitized(raw: String): String? {
        if (raw.isBlank() || raw.any { it.isISOControl() }) return null
        // git's scp-like ssh syntax has a public user, not URL credentials.
        return if ("://" in raw) {
            uriRemote(raw)
        } else if (raw.startsWith("git@")) {
            raw
        } else {
            raw.substringAfterLast('@')
        }
    }

    /** [raw] without what can carry a credential: its userinfo, query and fragment. Null when it is no URL. */
    private fun uriRemote(raw: String): String? {
        val address = raw.substringBefore('?').substringBefore('#')
        val authority = try {
            URI(address).rawAuthority
        } catch (failure: URISyntaxException) {
            HandledFailures.record("repo_origin.parse_url", failure)
            return null
        }
        if (authority == null || '@' !in authority) return address
        val separator = "://"
        val start = address.indexOf(separator) + separator.length
        return address.replaceRange(start, start + authority.length, authority.substringAfterLast('@'))
    }
}
