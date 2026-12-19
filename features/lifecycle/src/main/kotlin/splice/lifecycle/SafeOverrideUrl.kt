// Validates operator-supplied URL environment overrides (SPLICE_RELEASE_URL, SPLICE_PRICES_URL).
// Requires HTTPS, or HTTP strictly on loopback (local tests/proxies), with non-blank host and no
// userinfo or fragment, so an override can never downgrade remote fetches to cleartext MITM or
// leak credentials into logs.
package splice.lifecycle

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LoopbackOverride
import java.net.URI

internal class SafeOverrideUrl {
    fun parse(raw: String?, allowQuery: Boolean = false): URI? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = parseUri(trimmed) ?: return null
        return uri.takeIf { hasAllowedScheme(uri, trimmed) && hasCleanParts(uri, allowQuery) }
    }

    private fun parseUri(trimmed: String): URI? = Cancellables.runCatchingBestEffort { URI(trimmed) }
        .onFailure { HandledFailures.record("safe_override_url.parse", it) }
        .getOrNull()

    private fun hasAllowedScheme(uri: URI, raw: String): Boolean = when (uri.scheme?.lowercase()) {
        "https" -> true
        "http" -> LoopbackOverride.isLoopback(raw)
        else -> false
    }

    private fun hasCleanParts(uri: URI, allowQuery: Boolean): Boolean =
        !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null &&
            uri.rawFragment == null &&
            (allowQuery || uri.rawQuery == null)
}
