package splice.app.control.codemode

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import splice.app.control.ObservationPorts
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.codemode.bridge.clientscripts.ClientScriptRequest
import splice.codemode.bridge.clientscripts.ClientScriptStep
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures

/** Where Claude Code, through the mod Splice loads, runs a GPT script it was handed: each call asks for the script's
 *  next step or hands in what the last one asked for. A run's id is known only to the session it was sent to. */
internal class ClientScriptRoute(private val ports: ObservationPorts, private val guard: ControlGuard) {
    private val json = SpliceJson.ignoreUnknown

    fun register(route: Route) {
        route.post("/hooks/scripts/{run}") { guard.guarded(call, Door.SESSION) { step(call) } }
    }

    private suspend fun step(call: ApplicationCall) {
        val request = try {
            json.decodeFromString(ClientScriptRequest.serializer(), call.receiveText())
        } catch (failure: SerializationException) {
            HandledFailures.record("client_scripts.parse_body", failure)
            return call.respondText(
                """{"error":"expected a script step"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
        }
        val run = call.parameters["run"].orEmpty()
        val step = ports.turns.codeMode?.clientStep(run, request)
        if (step == null) {
            call.respondText("""{"error":"no such script"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
        } else {
            call.respondText(json.encodeToString(ClientScriptStep.serializer(), step), ContentType.Application.Json)
        }
    }
}
