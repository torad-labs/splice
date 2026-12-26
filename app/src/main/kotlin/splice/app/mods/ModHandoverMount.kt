package splice.app.mods

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import splice.app.control.ModPorts
import splice.app.control.api.ControlBodies
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.core.util.HandledFailures
import splice.http.JsonReply
import splice.modeshost.PROJECT_CALL_PATH
import splice.modeshost.ProjectToolCall
import splice.mods.handover.MOD_HANDOVER_PATH
import splice.mods.handover.ModHandoverBatch

internal class ModHandoverMount(private val ports: ModPorts, private val guard: ControlGuard) {
    fun register(route: Route) {
        route.post(MOD_HANDOVER_PATH) { guard.guarded(call, Door.MANAGEMENT_KEY) { receive(call) } }
        route.post(PROJECT_CALL_PATH) { guard.guarded(call, Door.MANAGEMENT_KEY) { answer(call) } }
    }

    /** A project's tool, called in an answer the retired daemon is still giving. */
    private suspend fun answer(call: ApplicationCall) {
        val asked = try {
            Json.decodeFromString<ProjectToolCall>(call.receiveText())
        } catch (failure: SerializationException) {
            HandledFailures.record("mods.handover.decode_call", failure)
            return error(call, HttpStatusCode.BadRequest, "Invalid project tool call.")
        }
        val reply = ports.projectCalls?.answer(asked)
            ?: return error(call, HttpStatusCode.ServiceUnavailable, "This daemon's mods are not running.")
        JsonReply(HttpStatusCode.OK, Json.encodeToString(reply)).send(call)
    }

    private suspend fun receive(call: ApplicationCall) {
        val runner = ports.modRunner
        val batch = try {
            Json.decodeFromString<ModHandoverBatch>(call.receiveText())
        } catch (failure: SerializationException) {
            HandledFailures.record("mods.handover.decode_batch", failure)
            null
        }
        when {
            runner == null -> error(
                call,
                HttpStatusCode.ServiceUnavailable,
                "This daemon has not loaded its mod runner.",
            )
            batch?.valid() != true -> error(call, HttpStatusCode.BadRequest, "Invalid mod handover batch.")
            !runner.acceptHandover(batch) -> error(
                call,
                HttpStatusCode.ServiceUnavailable,
                "This daemon is not taking handover batches yet, or is stopping.",
            )
            else -> JsonReply(HttpStatusCode.NoContent, "").send(call)
        }
    }

    private suspend fun error(call: ApplicationCall, status: HttpStatusCode, message: String) =
        JsonReply(status, ControlBodies.errorJson(message)).send(call)
}
