package splice.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import splice.core.server.SERVER_ROOT
import splice.core.wire.HttpStatus
import splice.server.caller.AdminAccess
import splice.server.caller.KeyAdmission
import splice.server.load.ServerLoad
import splice.server.pool.PoolReadinessEvidence
import splice.share.RefusalVoice

/** A read of the daemon's existing pool observations, never a probe. */
internal fun interface ReadinessPools {
    fun read(): List<PoolReadinessEvidence>
}

/** The operator's readiness view must run before the normal consuming key and drain guards. */
internal class ServerReadinessRoute(
    private val keys: KeyAdmission,
    private val admin: AdminAccess,
    private val load: ServerLoad,
    private val pools: ReadinessPools,
    private val voice: RefusalVoice,
) {
    suspend fun answered(call: ApplicationCall, path: List<String>): Boolean {
        if (call.request.httpMethod != HttpMethod.Get || path != readinessPath) return false
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val key = keys.verified(call)
        when {
            key == null -> voice.refuse(call, HttpStatus.UNAUTHORIZED, "a live server key is required")
            !admin.allowsOwner(call, key.person) ->
                voice.refuse(call, HttpStatus.FORBIDDEN, "admin access is required")
            else -> report(call)
        }
        return true
    }

    private suspend fun report(call: ApplicationCall) {
        val observed = pools.read().map(PoolReadinessView.Projection::of)
        val draining = load.draining
        val ready = !draining && observed.all { it.ready }
        val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        val report = ServerReadinessView(ready, draining, observed)
        call.respondText(Json.encodeToString(report), ContentType.Application.Json, status)
    }
}

private val readinessPath = listOf(SERVER_ROOT, "readiness")
