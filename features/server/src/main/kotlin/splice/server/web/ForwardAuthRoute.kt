package splice.server.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import splice.core.auth.BearerScheme
import splice.core.server.SERVER_ROOT
import splice.core.topology.ServerConfig
import splice.core.topology.ServerForwardAuth
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.AdminAccess
import splice.server.load.DrainGate
import splice.server.profile.KeyVerdict
import splice.server.profile.ListenerSignins
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.signin.SigninAttempts

/** Reverse-proxy identity checks keep answering while the server drains. Browser sign-in is separate: it can
 *  mint a session and is refused once the drain begins. */
internal class ForwardAuthRoute(
    private val server: ServerConfig,
    private val parts: ServerParts,
    private val access: AdminAccess,
    signins: ListenerSignins,
    attempts: SigninAttempts,
    private val voice: RefusalVoice,
    private val drain: DrainGate,
) {
    private val browser = server.forwardAuth?.takeIf { it.browserOrigin != null }?.let { policy ->
        BrowserForwardAuth(
            policy,
            checkNotNull(signins.browser),
            parts.keys,
            access,
            attempts,
            voice,
            signins.clock,
        )
    }

    fun asks(call: ApplicationCall, path: List<String>): Boolean =
        browser?.asks(path) == true || (path == forwardAuthPath && call.request.httpMethod in checkMethods)

    suspend fun answer(call: ApplicationCall, path: List<String>) {
        if (browser != null && browser.asks(path)) {
            // Login can mint a session; only the identity check stays open during a drain.
            if (!drain.refused(call, voice)) browser.answer(call, path)
            return
        }
        checkIdentity(call)
    }

    private suspend fun checkIdentity(call: ApplicationCall) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        if (drain.refusesRetiringAuth(call, voice)) return
        val policy = server.forwardAuth
            ?: return voice.refuse(call, HttpStatus.NOT_FOUND, "forward_auth is not configured on this server")
        when (val verdict = presented(call, policy)) {
            is KeyVerdict.Admitted -> respondAdmitted(call, policy, verdict.key)
            is KeyVerdict.Revoked -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "this key was revoked")
            is KeyVerdict.Expired -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "this key expired")
            KeyVerdict.Unknown -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "valid server key or session required")
        }
    }

    private suspend fun respondAdmitted(call: ApplicationCall, policy: ServerForwardAuth, key: ServerKey) {
        val admin = access.allows(call, key.person)
        if (!policy.admits(key.person, admin)) {
            voice.refuse(call, HttpStatus.FORBIDDEN, "${key.person} is not allowed to open dashboards here")
            return
        }
        val team = parts.people.team(key.person, server.teams)
        call.response.header("X-Splice-Person", key.person)
        team?.let { call.response.header("X-Splice-Team", it) }
        call.response.header("X-Splice-Admin", admin.toString())
        call.response.header(policy.emailHeader, key.person)
        policy.roleHeader?.let { call.response.header(it, if (admin) "admin" else "user") }
        call.respond(HttpStatusCode.OK)
    }

    private suspend fun presented(call: ApplicationCall, policy: ServerForwardAuth): KeyVerdict {
        val headers = call.request.headers
        val direct = headers[FORWARD_API_KEY_HEADER]?.trim()?.takeIf(String::isNotEmpty)
            ?: BearerScheme.bearerToken(headers[HttpHeaders.Authorization])
        return when {
            direct != null -> checked(direct, policy)
            browser == null -> checked(call.request.cookies[LEGACY_COOKIE], policy)
            else -> browser.session(call)?.let { KeyVerdict.Admitted(it) } ?: KeyVerdict.Unknown
        }
    }

    private suspend fun checked(raw: String?, policy: ServerForwardAuth): KeyVerdict =
        if (policy.recordKeyUse) parts.keys.admit(raw) else parts.keys.verify(raw)
}

internal const val FORWARD_AUTH_SEGMENT = "forward-auth"
internal val forwardAuthPath = listOf(SERVER_ROOT, FORWARD_AUTH_SEGMENT)
private val checkMethods = setOf(HttpMethod.Get, HttpMethod.Head)
private const val LEGACY_COOKIE = "splice_forward_auth"
private const val FORWARD_API_KEY_HEADER = "x-api-key"
