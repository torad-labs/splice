// NEW: v0.4.0 FEATURES.md §2 — daemon-lifetime observations of the Claude Code versions sending requests,
// against the tested version, for the drift warning.
package splice.core.version

import splice.core.GATEWAY_VERSION
import splice.core.TESTED_CLAUDE_CODE
import splice.core.client.ClientVersion
import splice.core.client.ClientVersionParser
import splice.core.model.PublishedRates
import splice.core.model.TestedClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/** Sessions remembered at once; a daemon that lives for months sees far more session ids than this,
 *  and the oldest are the ones whose warning was long since shown or moot (review 2026-09-14). */
private const val MAX_SESSIONS = 4_096

/** The newest Claude Code a release was run against since this build was made, as the price table in use names it
 *  (published-rates.tsv), or null when it names none. A test hands its own. */
public fun interface LaterTested {
    public fun named(): TestedClient?
}

/** Daemon-lifetime observations of the Claude Code versions sending message requests. */
public class ClientVersionTracker(
    testedVersion: String = TESTED_CLAUDE_CODE,
    private val parser: ClientVersionParser = ClientVersionParser(),
    private val later: LaterTested = LaterTested { PublishedRates.table().tested },
) {
    private data class SeenClient(val version: ClientVersion, val userAgent: String?)

    private val builtWith = requireNotNull(parser.parse(testedVersion)) {
        "tested Claude Code version must be dotted numeric: $testedVersion"
    }
    private val release = parser.parse(GATEWAY_VERSION)

    /** The version this build was run against, or a later one the price table says this release passed with. A line
     *  that names a release after this one says nothing of this one. */
    private val tested: ClientVersion
        get() = later.named()
            ?.takeIf { named -> release != null && parser.parse(named.fromSplice)?.let { release >= it } == true }
            ?.let { parser.parse(it.claudeCode) }
            ?.takeIf { it > builtWith }
            ?: builtWith
    private val observed = ConcurrentHashMap<String, ClientVersion>()
    private val newest = AtomicReference<SeenClient?>()

    // The whole observed User-Agent is retained because Anthropic's usage endpoint buckets its rate limit by it.
    private val statuslineWarned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val arrival = ConcurrentLinkedQueue<String>()

    public fun observe(sessionId: String?, userAgent: String?) {
        val session = sessionId?.takeIf(String::isNotBlank) ?: return
        val version = parser.fromUserAgent(userAgent) ?: return
        remember(version, userAgent)
        observed.compute(session) { _, current ->
            if (current == null) arrival.add(session)
            if (current == null || version > current) version else current
        }
        while (observed.size > MAX_SESSIONS) {
            val oldest = arrival.poll() ?: break
            observed.remove(oldest)
            statuslineWarned.remove(oldest)
        }
    }

    /** Publishes the full agent with its version, independently of bounded session retention. */
    private fun remember(version: ClientVersion, userAgent: String?) {
        newest.updateAndGet { current ->
            if (current == null || version >= current.version) SeenClient(version, userAgent) else current
        }
    }

    /** The whole User-Agent of the newest Claude Code this daemon has seen send a turn, or null before any has.
     *  Only a User-Agent whose Claude Code version parsed is ever remembered, so no other tool's identity can
     *  become the one splice presents. */
    public fun newestClaudeCodeUserAgent(): String? = newest.get()?.userAgent

    /** How many sessions are remembered right now (bounded by [MAX_SESSIONS]). */
    public fun remembered(): Int = observed.size

    /** One aggregate warning per caller invocation; reading it never consumes another surface. */
    public fun aggregateWarning(): String? {
        val against = tested
        return observed.values.maxOrNull()?.takeIf { it > against }?.let { warning(it, against) }
    }

    /** The warning at most once for this client session during this daemon's lifetime. */
    public fun statuslineWarning(sessionId: String?): String? {
        val session = sessionId?.takeIf(String::isNotBlank) ?: return null
        val against = tested
        val version = observed[session]?.takeIf { it > against } ?: return null
        return warning(version, against).takeIf { statuslineWarned.add(session) }
    }

    /** [than] is the tested version [version] was compared with: the price table can name a later one at any time. */
    private fun warning(version: ClientVersion, than: ClientVersion): String =
        "Claude Code ${version.wire} is newer than the version splice $GATEWAY_VERSION was tested with (${than.wire})"
}
