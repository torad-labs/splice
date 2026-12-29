package splice.usage.quota

import io.ktor.http.Headers

private val PROBE_HEADERS = setOf(
    "authorization",
    "accept",
    "chatgpt-account-id",
    "x-api-key",
    "x-grok-client-mode",
    "x-grok-client-version",
    "x-xai-token-auth",
)

/** The headers a usage request carries for one vendor or another, in the order they were received. */
internal fun probeHeaders(headers: Headers): List<Pair<String, String>> = headers.entries()
    .filter { it.key.lowercase() in PROBE_HEADERS }
    .map { it.key to it.value.joinToString(", ") }
