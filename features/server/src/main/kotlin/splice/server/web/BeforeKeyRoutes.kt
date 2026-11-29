package splice.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import splice.core.server.SERVER_HEALTH_ROUTE
import splice.server.load.DrainGate
import splice.server.load.ServerLoad
import splice.server.signin.SigninRoute
import splice.share.RefusalVoice

/** Open and read-only routes that do not consume a server key. Only liveness remains open during retirement. */
internal class BeforeKeyRoutes(
    private val load: ServerLoad,
    private val drain: DrainGate,
    private val signins: SigninRoute,
    private val readiness: ServerReadinessRoute,
    private val lifecycle: KeyLifecycleRoute,
    private val publicRoutes: ServerPublicRoutes,
) {
    suspend fun refusesRetiring(call: ApplicationCall, path: List<String>?, voice: RefusalVoice): Boolean =
        !isLiveness(call, path) && drain.refusesRetiringAuth(call, voice)

    private fun isLiveness(call: ApplicationCall, path: List<String>?): Boolean =
        call.request.httpMethod == HttpMethod.Get && path?.singleOrNull() == SERVER_HEALTH_ROUTE

    suspend fun answered(call: ApplicationCall, path: List<String>?): Boolean = when {
        path == null -> false
        isLiveness(call, path) -> {
            if (load.draining) {
                call.respondText(DRAINING_BODY, ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            } else {
                call.respondText(HEALTH_BODY, ContentType.Application.Json)
            }
            true
        }
        signins.asks(path) -> {
            signins.answer(call, path)
            true
        }
        else -> readiness.answered(call, path) || lifecycle.answered(call, path) || publicRoutes.answered(call, path)
    }
}

private const val HEALTH_BODY = """{"status":"ok"}"""
private const val DRAINING_BODY = """{"status":"draining"}"""
