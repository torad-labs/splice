package splice.app.control.api.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import splice.app.control.api.ControlBodies
import splice.core.util.HandledFailures
import splice.desktop.DesktopService
import splice.desktop.catalog.DoorCatalog
import splice.desktop.steer.HelperRequest
import splice.desktop.steer.ProjectControl
import splice.desktop.steer.ProjectControlStatus
import splice.desktop.steer.ProjectHook
import splice.desktop.steer.ProjectInbox
import splice.desktop.steer.ProjectMessage
import splice.desktop.steer.ProjectOrigin
import splice.desktop.steer.ProjectPoll
import splice.desktop.steer.ProjectReceipt
import splice.desktop.steer.ProjectResult
import splice.http.JsonReply
import splice.upstream.codemode.ProcessDispatchers

/** Authenticated bridge commands and receipts. The session hook gets neither this route nor a signing key. */
internal class ProjectInboxRoutes {
    private val io = ProcessDispatchers().io()

    suspend fun submit(call: ApplicationCall, inbox: ProjectInbox?) {
        if (inbox == null) return unavailable.send(call)
        val message = input<ProjectMessage>(call) ?: return
        reply(withContext(io) { inbox.submit(message) }).send(call)
    }

    suspend fun status(call: ApplicationCall, inbox: ProjectInbox?) {
        if (inbox == null) return unavailable.send(call)
        val id = call.parameters["id"].orEmpty()
        reply(withContext(io) { inbox.status(id) }).send(call)
    }

    suspend fun control(call: ApplicationCall, desktop: DesktopService) {
        val steer = desktop.steer ?: return unavailable.send(call)
        val request = input<ProjectControl>(call) ?: return
        val catalog = if (request.action == "set") DoorCatalog(desktop.lineup()) else null
        reply(withContext(io) { steer.control(request, catalog) }).send(call)
    }

    suspend fun helper(call: ApplicationCall, inbox: ProjectInbox?) {
        if (inbox == null) return unavailable.send(call)
        val request = input<HelperRequest>(call) ?: return
        val status = withContext(io) { inbox.coordinator.configure(request) }
        JsonReply(HttpStatusCode.OK, Json.encodeToString(status)).send(call)
    }

    suspend fun hook(call: ApplicationCall, inbox: ProjectInbox?, origin: ProjectOrigin) {
        if (inbox == null) return unavailable.send(call)
        val event = input<ProjectHook>(call) ?: return
        val poll = ProjectPoll(event.turn, call, origin)
        val dispatch = withContext(io) { inbox.coordinator.hook(poll, event) }
        if (dispatch == null) return JsonReply(HttpStatusCode.NoContent, "").send(call)
        JsonReply(HttpStatusCode.OK, Json.encodeToString(dispatch)).send(call)
    }

    private suspend inline fun <reified T> input(call: ApplicationCall): T? = try {
        Json.decodeFromString<T>(call.receiveText())
    } catch (failure: IllegalArgumentException) {
        HandledFailures.recordTypeOnly("desktop.project.parse", failure)
        reply(ProjectResult.Invalid).send(call)
        null
    }

    private val unavailable =
        JsonReply(HttpStatusCode.ServiceUnavailable, ControlBodies.errorJson("Desktop is offline"))

    private fun reply(result: ProjectResult): JsonReply = when (result) {
        is ProjectReceipt -> JsonReply(HttpStatusCode.OK, Json.encodeToString(result))
        is ProjectControlStatus -> JsonReply(HttpStatusCode.OK, Json.encodeToString(result))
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
