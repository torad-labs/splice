// Support types for local-runtime probing: per-tick probe deduplication (LocalProbeRound), cached runtime
// identity (#703), and the checked-rows result returned by LocalProbeInputs.
package splice.diagnostics.probe

import splice.core.model.DiscoveredModel
import splice.core.wire.HttpStatus
import splice.upstream.local.LocalRowVerdict
import splice.upstream.local.LocalRuntime
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
import java.util.concurrent.ConcurrentHashMap

internal data class ProbeRows(
    public val baseUrl: String,
    public val baseKey: String,
    public val rows: Map<String, Long>,
    public val declared: Map<String, Long?>,
    public val listsEvery: Boolean,
)

internal data class CachedRuntime(public val runtime: LocalRuntime, public val usesProps: Boolean) {
    public fun canReuseProps(listsEvery: Boolean): Boolean = usesProps && !listsEvery
}

/** One tick of local-runtime window refreshes (LocalRuntimeWatch): providers and heads that share a local runtime
 *  endpoint and send it the same headers share each probe reply within the tick, so the runtime is asked once per
 *  tick instead of once per provider or head. A single check outside a tick opens a round of its own, which still
 *  deduplicates `detect()` and `models()` within that pass (#703). */
public class LocalProbeRound {
    private val replies = ConcurrentHashMap<ProbeExchange, CachedReply>()

    public fun transport(headers: Map<String, String>, delegate: LocalHttp): RoundHttp =
        RoundHttp(headers.entries.associate { (name, value) -> name.lowercase() to value }, delegate, replies)
}

/** Deduplicates identical read-only probe requests within one [LocalProbeRound]: every `GET` with no body and
 *  Ollama's read-only `POST /api/show`, keyed by method, URL, body and case-insensitive headers. */
public class RoundHttp(
    private val headers: Map<String, String>,
    private val delegate: LocalHttp,
    private val replies: ConcurrentHashMap<ProbeExchange, CachedReply>,
) : LocalHttp {
    override fun invoke(method: String, url: String, body: String?): LocalHttpReply? {
        if (!cacheable(method, url, body)) return delegate(method, url, body)
        val exchange = ProbeExchange(method, url, body, headers)
        return replies.computeIfAbsent(exchange) { CachedReply(delegate(method, url, body)) }.reply
    }

    public fun answeredProps(root: String): Boolean =
        replies[ProbeExchange("GET", "$root/props", null, headers)]?.reply?.status == HttpStatus.OK

    private fun cacheable(method: String, url: String, body: String?): Boolean =
        (method == "GET" && body == null) || (method == "POST" && url.endsWith("/api/show"))
}

/** Held only while one tick runs. Its headers may carry a bearer token, so it never prints them. */
public data class ProbeExchange(
    public val method: String,
    public val url: String,
    public val body: String?,
    public val headers: Map<String, String>,
) {
    override fun toString(): String = "ProbeExchange($method $url)"
}

public data class CachedReply(public val reply: LocalHttpReply?)

/** What asking a local runtime about a head's rows found ([LocalProbeInputs.check]). */
public sealed class LocalRowsCheck {
    /** Nothing answers at the base URL. Boot proceeds as it always has (per-turn errors say why). */
    public data object Down : LocalRowsCheck()

    /** The runtime answered and its model list did not, so the rows stay unchecked. */
    public data class Unlisted(public val runtime: LocalRuntime) : LocalRowsCheck()

    /** The runtime's verdict on every row; [refused] is empty when it accepts them all. */
    public data class Checked(
        val runtime: LocalRuntime,
        val rows: Map<String, Long>,
        val refused: List<LocalRowVerdict>,
        val models: List<DiscoveredModel> = emptyList(),
    ) : LocalRowsCheck()
}
