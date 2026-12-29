package splice.app.control.api.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import splice.app.control.api.ControlBodies
import splice.core.util.HandledFailures
import splice.desktop.steer.ProjectInbox
import splice.desktop.steer.ProjectMessage
import splice.desktop.steer.ProjectReceipt
import splice.desktop.steer.ProjectResult
import splice.http.JsonReply
import splice.upstream.codemode.ProcessDispatchers

/** Authenticated bridge commands and receipts. The session hook gets neither this route nor a signing key. */
internal class ProjectInboxRoutes {
    private val io = ProcessDispatchers().io()

    suspend fun submit(call: ApplicationCall, inbox: ProjectInbox?) {
        if (inbox == null) return unavailable.send(call)
        val message = try {
            Json.decodeFromString<ProjectMessage>(call.receiveText())
        } catch (failure: IllegalArgumentException) {
            HandledFailures.recordTypeOnly("desktop.project.parse", failure)
            return reply(ProjectResult.Invalid).send(call)
        }
        reply(withContext(io) { inbox.submit(message) }).send(call)
    }

    suspend fun status(call: ApplicationCall, inbox: ProjectInbox?) {
        if (inbox == null) return unavailable.send(call)
        val id = call.parameters["id"].orEmpty()
        reply(withContext(io) { inbox.status(id) }).send(call)
    }

    private val unavailable =
        JsonReply(HttpStatusCode.ServiceUnavailable, ControlBodies.errorJson("Desktop is offline"))

    private fun reply(result: ProjectResult): JsonReply = when (result) {
        is ProjectReceipt -> JsonReply(HttpStatusCode.OK, Json.encodeToString(result))
        ProjectResult.Invalid ->
            JsonReply(HttpStatusCode.BadRequest, ControlBodies.errorJson("invalid Project message"))
        ProjectResult.Unsigned ->
            JsonReply(HttpStatusCode.Forbidden, ControlBodies.errorJson("invalid Project signature"))
        ProjectResult.Conflict ->
            JsonReply(HttpStatusCode.Conflict, ControlBodies.errorJson("ID belongs to another Project message"))
        ProjectResult.Absent ->
            JsonReply(HttpStatusCode.NotFound, ControlBodies.errorJson("unknown Project chat or message"))
    }
}
