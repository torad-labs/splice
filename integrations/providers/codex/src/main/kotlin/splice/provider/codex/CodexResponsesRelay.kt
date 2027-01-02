// NEW: gateway Responses. Codex and the ChatGPT app are this backend's own clients, so a request of theirs that the
// gateway sends on carries the headers they wrote for it, and they are given the reply headers they read.
//
// Sent on: the `x-codex-*` family (turn state, turn metadata, window id, beta features and the stream fields the
// client asked the backend to leave out, which change the stream it gets back) and the session, thread and request
// ids. Not sent on: `originator` and the client's user agent, which the backend has never had from splice and which
// this provider's own turns do not send, and the client's authorization, which is the gateway's key.
//
// Given back: the `x-codex-*` family (the turn state the client echoes on its next request, and the plan windows its
// own usage display reads), `openai-model` and `x-reasoning-included`, and the request id. Not given back:
// `x-models-etag`, which names the backend's model list, not the list the gateway serves this client; with it the
// client would take every answer as a sign that its list is stale.
//
// The names are the ones the 0.180 client carries (read from the installed program on Jan 1, 2027) and the ones it
// sent a recorder that day.
package splice.provider.codex

import splice.core.model.ModelCatalog
import splice.dialect.responses.ResponsesNativeRelay

internal class CodexResponsesRelay(catalog: ModelCatalog) : ResponsesNativeRelay(catalog) {
    override fun carries(name: String): Boolean {
        val header = name.lowercase()
        return header.startsWith(CODEX_FAMILY) || header in CARRIED
    }

    override fun returns(name: String): Boolean {
        val header = name.lowercase()
        return header.startsWith(CODEX_FAMILY) || header in RETURNED
    }
}

private const val CODEX_FAMILY = "x-codex-"
private val CARRIED = setOf(HEADER_SESSION_ID, HEADER_THREAD_ID, HEADER_CLIENT_REQUEST_ID, "x-openai-subagent")
private val RETURNED = setOf("openai-model", "x-reasoning-included", "x-request-id")
