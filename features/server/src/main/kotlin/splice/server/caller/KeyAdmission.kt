// Server mode (docs/specs/server-mode.md, F1). The key a request to the server listener presents, as `x-api-key` or
// as `Authorization: Bearer`, and whether it is one this server serves. A missing, unknown, revoked or expired key is
// a 401 `authentication_error` that says which and never repeats the key, and the address it came from is counted
// among the refused (RefusedCallers).
package splice.server.caller

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import splice.core.auth.BearerScheme
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.server.DelegationVerdict
import splice.server.KeyVerdict
import splice.server.ServerKey
import splice.server.ServerKeys
import splice.server.load.DrainGate
import splice.share.RefusalVoice
import java.time.Instant

internal class KeyAdmission(
    private val keys: ServerKeys,
    /** Who a request came from, behind the proxies `[server] trusted_proxies` names. */
    private val addresses: ClientAddresses,
    private val drain: DrainGate,
    log: LogSink,
) {
    private val refused = RefusedCallers(log)

    /** The live key [call] presents, or null after answering a retry for retirement or a credential refusal. */
    suspend fun admitted(call: ApplicationCall, voice: RefusalVoice): ServerKey? {
        if (drain.refusesRetiringAuth(call, voice)) return null
        val presented = presented(call)
        val why = when (val verdict = keys.admit(presented)) {
            is KeyVerdict.Admitted -> return verdict.key
            is KeyVerdict.Revoked -> revoked(verdict.key)
            is KeyVerdict.Expired -> expired(verdict.key)
            KeyVerdict.Unknown -> if (presented == null) NO_KEY_SENT else "this key is not one this server issued"
        }
        // Admission may wait for a sign-in write while handover seals the store. Its refusal is then not authoritative.
        if (!drain.refusesRetiringAuth(call, voice)) {
            val forwarded = call.request.headers.getAll(HttpHeaders.XForwardedFor)?.joinToString(",")
            refused.refused(addresses.of(call.request.origin.remoteAddress, forwarded), why)
            voice.refuse(call, HttpStatus.UNAUTHORIZED, why)
        }
        return null
    }

    /** The live key for a read-only check, with no admission, use timestamp, or rotation. */
    fun verified(call: ApplicationCall): ServerKey? = (keys.verify(presented(call)) as? KeyVerdict.Admitted)?.key

    fun delegation(call: ApplicationCall, targets: List<String>): DelegationVerdict =
        keys.delegation(presented(call), targets)

    private fun presented(call: ApplicationCall): String? {
        val headers = call.request.headers
        return headers[API_KEY_HEADER]?.trim()?.takeIf(String::isNotEmpty)
            ?: BearerScheme.bearerToken(headers[HttpHeaders.Authorization])
    }

    private fun revoked(key: ServerKey): String = when (val newer = key.supersededBy) {
        null -> "this key was revoked; ask the server's operator for a new one"
        else ->
            "this key was replaced by a newer sign-in on the same device ($newer); " +
                "sign in again (`splice login <server>`) if this device has lost it"
    }

    private fun expired(key: ServerKey): String {
        val since = key.expiresAt?.let { " on ${Instant.ofEpochMilli(it)}" }.orEmpty()
        return "this key expired$since; ask the server's operator for a new one"
    }
}

// The header Claude Code and the Anthropic SDKs send an API key in.
private const val API_KEY_HEADER = "x-api-key"

private const val NO_KEY_SENT = "no key was sent; send yours as x-api-key or as Authorization: Bearer"
