package splice.server.routes

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import splice.core.server.ShareInfo
import splice.core.server.ShareOffer
import splice.core.server.SharedHead
import splice.core.server.SharedHeads
import splice.core.server.SharedLaunch
import splice.core.server.SharedLaunchRead
import splice.core.topology.SHARE_AUTH_PARAM
import splice.core.topology.SHARE_MODELS_PARAM
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice

internal class ShareCatalog(
    private val heads: SharedHeads,
    /** Blocking work runs here: reading a head's logins and its live launch. */
    private val io: CoroutineDispatcher,
    private val errors: RefusalVoice,
) {
    private val json = Json { encodeDefaults = true }

    /** `GET /`: this machine and each command it offers, with its head, models and logins. */
    public suspend fun directory(call: ApplicationCall) {
        val offers = withContext(io) {
            heads.offered().map { head ->
                val models = (head.launch() as? SharedLaunchRead.Read)?.launch?.models?.offered.orEmpty()
                ShareOffer(head.command, head.key, head.running(), models, head.logins())
            }
        }
        val body = json.encodeToString(ShareInfo.serializer(), ShareInfo(heads.machine, offers))
        call.respondText(body, ContentType.Application.Json)
    }

    /** `GET /<command>/launch?auth=&models=`: what the other machine's launch needs, filtered by both params. */
    public suspend fun launch(call: ApplicationCall, head: SharedHead) {
        if (!head.running()) return notRunning(call, head)
        val params = call.request.queryParameters
        val read = withContext(io) { head.launch(params[SHARE_AUTH_PARAM], params[SHARE_MODELS_PARAM]) }
        when (read) {
            is SharedLaunchRead.Read -> {
                val body = json.encodeToString(SharedLaunch.serializer(), read.launch)
                call.respondText(body, ContentType.Application.Json)
            }
            is SharedLaunchRead.Refused -> errors.refuse(call, read.status, read.why)
        }
    }

    public suspend fun notRunning(call: ApplicationCall, head: SharedHead): Unit = notRunning(call, head.command)

    /** Says [command] is not running here, in the route's own error shape. */
    public suspend fun notRunning(call: ApplicationCall, command: String) {
        val why = "$command is not running on ${heads.machine}; `splice restart` there starts it again"
        errors.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, why)
    }
}
