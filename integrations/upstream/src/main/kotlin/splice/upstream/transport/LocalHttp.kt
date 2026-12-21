// NEW: v0.4.0 FEATURES.md §10 — the one network seam the local-runtime probe speaks through.
// Moved from :dialects-openai-chat to :upstream (V4-103): probing a user-managed runtime is a
// provider-contract concern, not a chat-dialect fact. The JDK implementation (JdkLocalHttp) stays
// in :app, which owns the network.
package splice.upstream.transport

import splice.core.wire.ProbeHttp
import splice.core.wire.ProbeHttpReply

public data class LocalHttpReply(override val status: Int, override val body: String) : ProbeHttpReply

/** The one seam to the network: GET or POST a URL, or null when the runtime is unreachable. */
public fun interface LocalHttp : ProbeHttp {
    override operator fun invoke(method: String, url: String, body: String?): LocalHttpReply?
}
