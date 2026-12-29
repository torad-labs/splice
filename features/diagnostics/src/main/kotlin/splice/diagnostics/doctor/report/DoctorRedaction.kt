// The one redaction pass every free-text field of `splice doctor --json` goes through, the log tail included. Text is
// kept except for what it masks: credential shapes (bearer and JWT tokens, key=value secrets, provider keys, long
// opaque tokens), e-mail addresses, UUID-shaped ids and any path outside splice's own directories and the system's; the
// home directory reads as ~. What a person or a model wrote into a log line is masked before this pass
// (DoctorLogPayloads).
package splice.diagnostics.doctor.report

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.diagnostics.doctor.doctorLinks
import java.net.URI
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Paths the report may name: splice's own config, install and cache dirs (its state and log dirs
 *  arrive from StatePaths, never as a literal), Claude Code's, the local runtimes', the system's
 *  binaries and config, and the daemon's own URL routes. Everything else (a session cwd, a project
 *  checkout, a scratch directory, a private file) is masked whole. */
private val ALLOWED_FILESYSTEM_PREFIXES = listOf(
    "~/.config/splice", "~/.local/share/splice", "~/.local/bin", "~/.cache/splice",
    "~/${UserHome.CLAUDE_DIR}", "~/.lmstudio", "~/.ollama",
    "/usr", "/etc",
)
private val ALLOWED_ROUTE_PREFIXES = listOf("/api", "/health", "/v1", "/launch", "/statusline")

/** What [DoctorRedaction.host] reports for a URL that does not parse — the outcome the parse
 *  failure is classified into, since the URL itself is never echoed. */
private const val UNPARSABLE_HOST = "<unparsable>"

internal class DoctorRedaction(private val home: Path, spliceDirs: List<Path> = emptyList()) {

    private val allowedPathPrefixes: List<Path> =
        ALLOWED_FILESYSTEM_PREFIXES.map { Path.of(it).normalize() } +
            spliceDirs.map {
                Path.of(it.toString().replace(home.toString(), "~")).normalize()
            }

    // The public pages doctor's own fixes link to, as the path pass sees them: everything after the
    // scheme's colon. Only these exact links pass; any other URL keeps its host-and-path mask.
    private val links = doctorLinks.map { it.substringAfter(':') }.toSet()
    private val allowedExactPaths = links + setOf("/", "~")

    private val jwt = Regex("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}")
    private val bearer = Regex("(?i)\\bbearer\\s+\\S+")

    // The key may be quoted and so may the value, in JSON inside a string too (\"key\": \"a b\"). The quotes and the
    // separator are kept; a quoted value is masked to its closing quote, or to the end of a text cut off before it, and
    // an unquoted one up to the next whitespace or quote.
    private val keyValue = Regex(
        "(?i)\\b([a-z0-9_-]*(?:key|token|secret|password|passwd|pwd|cookie|signature|credential|authorization)" +
            "[a-z0-9_-]*)(\\\\*[\"']?\\s*[=:]\\s*)" +
            "(?:(\\\\+[\"'])(?:(?!\\\\+[\"'])[\\s\\S])+|(\")(?:\\\\[\\s\\S]|[^\"\\\\])+|" +
            "(')(?:\\\\[\\s\\S]|[^'\\\\])+|[^\\s\"']+)",
    )
    private val providerKey = Regex("\\b(sk|xai|gsk|xoxb|ghp|github_pat)[-_][A-Za-z0-9_-]{8,}")
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val uuid = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
    private val opaque = Regex("\\b[A-Za-z0-9_-]{32,}\\b")

    /** A path and, after it, every word up to the next delimiter or the next path start: a foreign
     *  path may carry spaces ("Secret Merger", "Secret Merger/client"), and nothing in free text
     *  says where such a name ends, so the whole remainder of the value is masked with it. An
     *  allowed path keeps its remainder. The leading path decides the verdict. */
    private val pathToken = Regex(
        "(?<=^|[\\s\"'(=:,\\[])((?:~|/)[^\\s\"'),;\\]]*)((?:\\s+[^\\s\"'),;\\]/~][^\\s\"'),;\\]]*)*)",
    )

    /** [value] with the home directory shown as `~` and nothing else changed. */
    fun home(value: String): String = value.replace(home.toString(), "~")

    /** Free text: home shown as `~`, every credential shape, e-mail, UUID id and foreign path masked. */
    fun text(value: String): String = home(value)
        .replace(jwt, "<redacted:jwt>")
        .replace(bearer, "Bearer <redacted>")
        .replace(keyValue) { it.groupValues.drop(1).joinToString("") + "<redacted>" }
        .replace(providerKey, "<redacted:key>")
        .replace(email, "<redacted:email>")
        .replace(uuid, "<redacted:id>")
        .replace(opaque, "<redacted:token>")
        .replace(pathToken) { m -> if (allowedPath(m.groupValues[1])) m.value else "<redacted:path>" }

    private fun allowedPath(path: String): Boolean = when {
        path in allowedExactPaths -> true
        ALLOWED_ROUTE_PREFIXES.any { path == it || path.startsWith("$it/") } -> true
        else -> try {
            val normalized = Path.of(path).normalize()
            allowedPathPrefixes.any { normalized.startsWith(it) }
        } catch (failure: InvalidPathException) {
            HandledFailures.record("doctor_redaction.allowed_path", failure)
            false
        }
    }

    /** A rendered failure (SafeFailureText already drops messages that quote bytes; the path a
     *  FileSystemException names still goes through the path allowlist here). */
    fun failure(e: Throwable): String = text(SafeFailureText.render(e))

    /** Only the host of a URL — never userinfo, path or query, which is where credentials ride — and
     *  through the same shape pass as every other string: a key- or UUID-shaped label (a per-tenant
     *  endpoint) is masked like the token it is (review 2026-09-14). */
    fun host(url: String): String =
        Cancellables.runCatchingCancellable { URI.create(url).host }
            .fold(
                onSuccess = { host -> host?.takeIf { it.isNotBlank() }?.let(::text) ?: UNPARSABLE_HOST },
                onFailure = { failure ->
                    HandledFailures.record("doctor_redaction.parse_host", failure)
                    UNPARSABLE_HOST
                },
            )
}
