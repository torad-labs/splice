// NEW: desktop-door (docs/specs/desktop-door.md). The control port's routes for the door and for the two commands
// that drive it:
//
//   POST /door/v1/messages[?beta=true]                  a turn, behind Desktop's key or the terminal's and no other
//   POST /door/v1/messages/count_tokens[?beta=true]     a count, behind the same two keys
//   GET  /door/v1/models[?limit=&after_id=]             the Splice gateway's model list, as Claude Desktop's and
//                                                       Claude Code's discovery read it (DoorCatalog/GatewayModels),
//                                                       behind the same two keys
//   GET  /gateway/v1/models[?client_version=]           the same list at the gateway's own address; with
//                                                       `client_version`, as Codex and the ChatGPT app read a model
//                                                       list (CodexModelList), behind the same two keys
//   POST /gateway/v1/responses                          an OpenAI Responses request, sent on as it came to the
//                                                       provider of the model it names when that provider's upstream
//                                                       speaks Responses (ResponsesDoor), behind the same two keys
//   POST /gateway/v1/chat/completions                   an OpenAI Chat Completions request, answered by the turn
//                                                       every caller of the gateway gets, whatever API the model's
//                                                       provider speaks, and said back in Chat Completions
//                                                       (ChatCompletionsDoor), behind the same two keys
//   ... /desktop/v1/...                                 the same three routes at the door's path before it had two
//                                                       callers, for a Desktop set up then
//   ... /remote-door/v1/...                             the same three routes, relayed to another machine's door
//                                                       for Claude (Splice) on it, behind Desktop's key alone
//                                                       (RemoteDoorRelay, desktop-remote-door)
//   GET  /api/desktop                                   what `splice desktop` says, behind the management key
//   POST /api/desktop/on                                {"model"?, "door"?}: `splice desktop on [--model]
//                                                       [--door]`, which puts splice's configuration in Claude
//                                                       Desktop (desktop-full), on another machine's door with
//                                                       "door" (desktop-remote-door)
//   POST /api/desktop/off                               `splice desktop off`
//   POST /api/desktop/rotate-key                        `splice desktop rotate-key`
//   POST /api/desktop/publish                           re-publish inferenceModels into every Desktop library on the
//                                                       door, including newly created side-by-side folders; a 500
//                                                       names each one that could not be written, with why
//   GET | PATCH /api/desktop/policy                     the Desktop policy keys the console sets, and setting them
//                                                       (DesktopPolicyRoutes)
//   GET | PATCH /api/desktop/harnesses                 which program each Desktop session runs on, by model family,
//                                                       and choosing it (DesktopHarnessRoutes)
//   GET  /api/claude                                   what `splice claude` says (docs/specs/door-default.md)
//   POST /api/claude/door                               {"model"?, "path"?}: `splice claude door [--model]`,
//                                                       linking `claude` to splice where it is not yet, for the
//                                                       shell whose PATH `path` is (ClaudeLink)
//
// The door is on the control port, whose number splice.toml fixes, so its address is the same at every start. The
// desktop key and the terminal's key each open only the door's routes, and the management and turn keys do not open
// them.
package splice.app.control

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import splice.app.control.api.ControlBodies
import splice.app.control.api.desktop.DesktopPolicyRoutes
import splice.app.control.api.desktop.PolicyTargetSource
import splice.app.control.api.desktop.ProjectInboxRoutes
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.desktop.DESKTOP_ERROR_PREFIX
import splice.desktop.DESKTOP_PATH
import splice.desktop.DOOR_PATH
import splice.desktop.DesktopService
import splice.desktop.GATEWAY_MOUNT
import splice.desktop.REMOTE_DOOR_PATH
import splice.desktop.harness.DesktopHarnessRoutes
import splice.desktop.harness.HarnessTargetSource
import splice.desktop.setup.DesktopAct
import splice.desktop.steer.DesktopProjectOrigin
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.DesktopThreadRelay
import splice.desktop.steer.ProjectOrigin
import splice.desktop.steer.ProjectPoll
import splice.desktop.steer.SteerDelivery
import splice.desktop.steer.SteerIntent
import splice.desktop.steer.SteerSubmission
import splice.http.JsonBody
import splice.http.JsonReply
import splice.http.RefusalVoice
import splice.upstream.codemode.ProcessDispatchers

internal class DesktopRoutes(
    private val ports: GatewayPorts,
    private val guard: ControlGuard,
    private val link: ClaudeLink,
    /** Where the Desktop policy routes find the daemon's Desktop part: the daemon's own, but a test's fixture. */
    policyTargets: PolicyTargetSource = PolicyTargetSource { ports.desktop },
    /** Where the harness routes find the daemon's harness map: the daemon's own, but a test's fixture. */
    harnessTargets: HarnessTargetSource = HarnessTargetSource { ports.desktop },
    private val threads: DesktopThreadRelay? = null,
    private val projectOrigin: ProjectOrigin = DesktopProjectOrigin(),
) {
    private val projects = ProjectInboxRoutes()
    private val wire = SteerWire()
    private val io = ProcessDispatchers().io()
    private val jsonBody = JsonBody()
    private val voice = RefusalVoice(DESKTOP_ERROR_PREFIX)
    private val policy = DesktopPolicyRoutes(policyTargets)
    private val harnesses = DesktopHarnessRoutes(harnessTargets)

    fun register(route: Route) {
        listOf(DOOR_PATH, DESKTOP_PATH).forEach { at ->
            route.post("$at/v1/messages") {
                val desktop = atDoor(call) ?: return@post
                desktop.door.messages(call)
            }
            route.post("$at/v1/messages/count_tokens") {
                val desktop = atDoor(call) ?: return@post
                desktop.door.countTokens(call)
            }
            route.get("$at/v1/models") {
                val desktop = atDoor(call) ?: return@get
                desktop.door.models(call)
            }
        }
        route.get("$GATEWAY_MOUNT/v1/models") {
            val desktop = atDoor(call) ?: return@get
            desktop.door.gatewayModels(call)
        }
        route.post("$GATEWAY_MOUNT/v1/chat/completions") {
            val desktop = atDoor(call) ?: return@post
            desktop.door.chatCompletions(call)
        }
        route.post("$GATEWAY_MOUNT/v1/responses") {
            val desktop = atDoor(call) ?: return@post
            desktop.door.responses(call)
        }
        route.post("$REMOTE_DOOR_PATH/v1/messages") { atDoor(call)?.remote?.answer(call) }
        route.post("$REMOTE_DOOR_PATH/v1/messages/count_tokens") { atDoor(call)?.remote?.answer(call) }
        route.get("$REMOTE_DOOR_PATH/v1/models") { atDoor(call)?.remote?.answer(call) }
        route.get("/api/desktop") { guard.guarded(call) { state(call) } }
        route.post("/api/desktop/on") { guard.guarded(call) { on(call) } }
        route.post("/api/desktop/off") { guard.guarded(call) { act(call) { it.switch.off() } } }
        route.post("/api/desktop/rotate-key") { guard.guarded(call) { act(call) { it.switch.rotate() } } }
        route.post("/api/desktop/publish") { guard.guarded(call) { publish(call) } }
        projectRoutes(route)
        route.post("/api/desktop/steer") { guard.guarded(call) { steer(call) } }
        route.get("/api/desktop/steer/{id}") { guard.guarded(call) { steerStatus(call) } }
        route.get("/hooks/steer/next") { guard.guarded(call, Door.SESSION) { steerNext(call) } }
        route.post("/hooks/steer/receipt") { guard.guarded(call, Door.SESSION) { steerReceipt(call) } }
        route.post("/hooks/steer/idle") { guard.guarded(call, Door.SESSION) { steerIdle(call) } }
        route.post("/hooks/steer/thread") { guard.guarded(call, Door.SESSION) { threadMail(call) } }
        route.get("/api/desktop/policy") { guard.guarded(call) { policy.read(call) } }
        route.patch("/api/desktop/policy") { guard.guarded(call) { policy.patch(call) } }
        route.get("/api/desktop/harnesses") { guard.guarded(call) { harnesses.read(call) } }
        route.patch("/api/desktop/harnesses") { guard.guarded(call) { harnesses.patch(call) } }
        route.get("/api/claude") { guard.guarded(call) { claudeState(call) } }
        route.post("/api/claude/door") { guard.guarded(call) { toDoor(call) } }
    }

    private suspend fun state(call: ApplicationCall) {
        val desktop = opened(call) ?: return
        JsonReply(HttpStatusCode.OK, desktop.state().toString()).send(call)
    }

    private suspend fun claudeState(call: ApplicationCall) {
        val desktop = opened(call) ?: return
        JsonReply(HttpStatusCode.OK, desktop.claudeState().toString()).send(call)
    }

    /** The model is checked, then `claude` linked for the caller's shell (`path`, its PATH), then the lane moved, so a
     *  refusal at either step changes nothing. */
    private suspend fun toDoor(call: ApplicationCall) {
        val body = jsonBody.parse(call)
        val model = JsonScalars.str(body, "model")?.ifEmpty { null }
        val path = JsonScalars.str(body, "path")
        act(call, CLAUDE) { desktop ->
            desktop.claude.refusal(model) ?: when (val linked = link.link(path)) {
                is DesktopAct.Refused -> linked
                is DesktopAct.Done -> when (val done = desktop.claude.toDoor(model)) {
                    is DesktopAct.Done -> done.copy(
                        said = listOf(done.said, linked.said).filter(String::isNotEmpty).joinToString("; "),
                    )
                    is DesktopAct.Refused -> done
                }
            }
        }
    }

    private suspend fun on(call: ApplicationCall) {
        val body = jsonBody.parse(call)
        val model = JsonScalars.str(body, "model")?.ifEmpty { null }
        val replaceDefault = JsonScalars.str(body, "replace_default") == "true"
        val door = JsonScalars.str(body, "door")?.ifEmpty { null }
        act(call) {
            if (door == null) {
                it.switch.on(model, replaceDefault)
            } else {
                it.switch.onRemote(door, model, replaceDefault)
            }
        }
    }

    private suspend fun publish(call: ApplicationCall) {
        if (opened(call) == null) return
        val unwritten = ports.desktop?.publishAgain().orEmpty()
        if (unwritten.isNotEmpty()) {
            val why = ControlBodies.errorJson(unwritten.joinToString("; "))
            return JsonReply(HttpStatusCode.InternalServerError, why).send(call)
        }
        JsonReply(HttpStatusCode.OK, buildJsonObject { put("ok", true) }.toString()).send(call)
    }

    private fun projectRoutes(route: Route) {
        route.post("/api/desktop/project-control") {
            guard.guarded(call, Door.MANAGEMENT_KEY) { opened(call)?.let { projects.control(call, it) } }
        }
        route.post("/api/desktop/project-helper") {
            guard.guarded(call, Door.MANAGEMENT_KEY) { steerOf(call)?.let { projects.helper(call, it.projects) } }
        }
        route.post("/hooks/steer/project") {
            guard.guarded(call, Door.SESSION) { steerOf(call)?.let { projects.hook(call, it.projects, projectOrigin) } }
        }
        route.post("/api/desktop/project-inbox") {
            guard.guarded(call, Door.MANAGEMENT_KEY) { steerOf(call)?.let { projects.submit(call, it.projects) } }
        }
        route.get("/api/desktop/project-inbox/{id}") {
            guard.guarded(call, Door.MANAGEMENT_KEY) { steerOf(call)?.let { projects.status(call, it.projects) } }
        }
    }

    /** The open Desktop part's steer line, or null once its absence is answered. */
    private suspend fun steerOf(call: ApplicationCall): DesktopSteer? {
        val steer = (opened(call) ?: return null).steer
        if (steer == null) {
            JsonReply(HttpStatusCode.ServiceUnavailable, ControlBodies.errorJson(NOT_OPEN)).send(call)
        }
        return steer
    }

    /** The session a request names, or null once a request that names none is answered. */
    private suspend fun sessionOf(call: ApplicationCall): String? {
        val session = call.request.queryParameters[STEER_KEY_SESSION]?.trim().orEmpty()
        if (session.isNotEmpty()) return session
        JsonReply(HttpStatusCode.BadRequest, ControlBodies.errorJson("session is required")).send(call)
        return null
    }

    private suspend fun steer(call: ApplicationCall) {
        val steer = steerOf(call) ?: return
        val body = jsonBody.parse(call)
        val target = JsonScalars.str(body, STEER_KEY_TARGET).orEmpty()
        val id = JsonScalars.str(body, "id").orEmpty()
        val text = JsonScalars.str(body, "text").orEmpty()
        val signature = JsonScalars.str(body, "signature").orEmpty()
        val intent = wire.intent(body)
        val submission = withContext(io) { steer.submit(target, id, text, signature, intent) }
        when (val result = submission) {
            is SteerSubmission.Handed -> JsonReply(
                HttpStatusCode.OK,
                buildJsonObject {
                    put(STEER_KEY_STATUS, SteerDelivery.HANDED.wire)
                    put(STEER_KEY_DELIVERY, SteerDelivery.HANDED.wire)
                    put("id", result.id)
                    put(STEER_KEY_TARGET, result.target)
                    put("aliases", JsonArray(result.aliases.map(::JsonPrimitive)))
                    wire.owner(this, result.gateway, result.effect)
                }.toString(),
            ).send(call)
            is SteerSubmission.NotActive -> JsonReply(
                HttpStatusCode.OK,
                buildJsonObject {
                    put(STEER_KEY_STATUS, SteerDelivery.NOT_ACTIVE.wire)
                    put(STEER_KEY_DELIVERY, SteerDelivery.NOT_ACTIVE.wire)
                    put("id", result.id)
                    put(STEER_KEY_TARGET, result.target)
                }.toString(),
            ).send(call)
            is SteerSubmission.Duplicate -> JsonReply(
                HttpStatusCode.OK,
                buildJsonObject {
                    put(STEER_KEY_STATUS, "duplicate")
                    put(STEER_KEY_DELIVERY, result.delivery.wire)
                    wire.owner(this, result.gateway, result.effect)
                    put("id", result.id)
                    put(STEER_KEY_TARGET, result.target)
                }.toString(),
            ).send(call)
            is SteerSubmission.Ambiguous -> wire.ambiguous(result).send(call)
            is SteerSubmission.IdConflict -> JsonReply(
                HttpStatusCode.Conflict,
                ControlBodies.errorJson("Check this ID’s receipt. Use a new ID only for a separate send."),
            ).send(call)
            is SteerSubmission.InvalidInput -> JsonReply(
                HttpStatusCode.BadRequest,
                ControlBodies.errorJson(result.reason),
            ).send(call)
            SteerSubmission.InvalidSignature -> JsonReply(
                HttpStatusCode.Forbidden,
                ControlBodies.errorJson(
                    "Invalid Torad Code signature. Resubmit the original signed request from the bridge.",
                ),
            ).send(call)
        }
    }

    private suspend fun steerStatus(call: ApplicationCall) {
        val steer = steerOf(call) ?: return
        val id = call.parameters["id"]?.trim().orEmpty()
        val found = withContext(io) { steer.status(id) }
        if (found == null) {
            return JsonReply(HttpStatusCode.NotFound, ControlBodies.errorJson("unknown steer id")).send(call)
        }
        JsonReply(
            HttpStatusCode.OK,
            buildJsonObject {
                put("id", found.id)
                put(STEER_KEY_TARGET, found.target)
                put(STEER_KEY_DELIVERY, found.delivery.wire)
                wire.owner(this, found.gateway)
            }.toString(),
        ).send(call)
    }

    private suspend fun threadMail(call: ApplicationCall) {
        opened(call) ?: return
        val relay = threads ?: return JsonReply(
            HttpStatusCode.ServiceUnavailable,
            ControlBodies.errorJson(NOT_OPEN),
        ).send(call)
        val body = jsonBody.parse(call)
        val session = JsonScalars.str(body, STEER_KEY_SESSION).orEmpty()
        val turn = JsonScalars.str(body, "turn").orEmpty()
        if (session.isBlank() || turn.isBlank()) {
            val error = ControlBodies.errorJson("session and turn are required")
            return JsonReply(HttpStatusCode.BadRequest, error).send(call)
        }
        val id = JsonScalars.str(body, "id")
        if (id != null) {
            relay.report(session, id, body?.get("refused") == JsonPrimitive(true))
            return JsonReply(HttpStatusCode.NoContent, "").send(call)
        }
        val limit = JsonScalars.long(body, "timeout_ms")?.coerceIn(STEER_POLL_MIN_MS, STEER_POLL_MAX_MS)
        val item = relay.next(session, turn, limit ?: STEER_POLL_DEFAULT_MS)
            ?: return JsonReply(HttpStatusCode.NoContent, "").send(call)
        val dispatch = buildJsonObject {
            put("id", item.id)
            put("thread", item.thread)
            put("text", item.text)
        }
        JsonReply(HttpStatusCode.OK, dispatch.toString()).send(call)
    }

    private suspend fun steerNext(call: ApplicationCall) {
        val steer = steerOf(call) ?: return
        val session = sessionOf(call) ?: return
        val timeoutMs = call.request.queryParameters["timeout_ms"]
            ?.toLongOrNull()
            ?.coerceIn(STEER_POLL_MIN_MS, STEER_POLL_MAX_MS)
            ?: STEER_POLL_DEFAULT_MS
        val turn = call.request.queryParameters["turn"]?.takeIf { it.isNotBlank() }
        val poll = turn?.let { ProjectPoll(it, call, projectOrigin) }
        val delivered = withContext(io) { steer.takeNext(session, timeoutMs, poll) }
        if (delivered == null) {
            JsonReply(HttpStatusCode.NoContent, "").send(call)
            return
        }
        JsonReply(
            HttpStatusCode.OK,
            buildJsonObject {
                if (delivered.stopTurn != null) {
                    put("stopTurn", delivered.stopTurn)
                    return@buildJsonObject
                }
                put("id", delivered.id)
                put("text", delivered.text)
                put("asUser", delivered.asUser)
                delivered.confirmation?.let { put("confirmation", Json.encodeToJsonElement(it)) }
            }.toString(),
        ).send(call)
    }

    private suspend fun steerReceipt(call: ApplicationCall) {
        val steer = steerOf(call) ?: return
        val body = jsonBody.parse(call)
        val id = JsonScalars.str(body, "id").orEmpty()
        val rawStatus = JsonScalars.str(body, STEER_KEY_STATUS).orEmpty()
        val delivery = when (rawStatus) {
            SteerDelivery.ENTERED.wire -> SteerDelivery.ENTERED
            SteerDelivery.MISSED.wire -> SteerDelivery.MISSED
            SteerDelivery.UNKNOWN.wire -> SteerDelivery.UNKNOWN
            else -> return JsonReply(
                HttpStatusCode.BadRequest,
                ControlBodies.errorJson("status must be entered, missed, or unknown"),
            ).send(call)
        }
        val recorded = withContext(io) { steer.recordReceipt(id, delivery) }
        if (!recorded) {
            return JsonReply(HttpStatusCode.NotFound, ControlBodies.errorJson("unknown steer id")).send(call)
        }
        JsonReply(HttpStatusCode.OK, buildJsonObject { put("ok", true) }.toString()).send(call)
    }

    private suspend fun steerIdle(call: ApplicationCall) {
        val steer = steerOf(call) ?: return
        val session = sessionOf(call) ?: return
        steer.markIdle(session, call.request.queryParameters["turn"])
        JsonReply(HttpStatusCode.NoContent, "").send(call)
    }

    /** [doing] done, answered with what changed and the state after it ([of]'s), or refused with nothing changed. */
    private suspend fun act(call: ApplicationCall, of: DoorState = DESKTOP, doing: DesktopDoing) {
        val desktop = opened(call) ?: return
        when (val done = doing(desktop)) {
            is DesktopAct.Refused -> {
                val payload = refusalPayload(done)
                JsonReply(HttpStatusCode.fromValue(done.status), payload).send(call)
            }
            is DesktopAct.Done -> {
                val said = mapOf("said" to JsonPrimitive(done.said), "default_from" to JsonPrimitive(done.default))
                JsonReply(HttpStatusCode.OK, JsonObject(of(desktop) + said).toString()).send(call)
            }
        }
    }

    private fun refusalPayload(refused: DesktopAct.Refused): String =
        if (refused.code != null || refused.remediation != null) {
            buildJsonObject {
                put("error", refused.why)
                refused.code?.let { put("code", it) }
                refused.remediation?.let { put("remediation", it) }
            }.toString()
        } else {
            ControlBodies.errorJson(refused.why)
        }

    /** The door a caller knocks at, or null with a 401 answered where this control plane has none. No key opens a door
     *  that is not there, so the caller is refused as one without the desktop key is at an open door: a route that
     *  said "not open" before it asked for a key would tell anyone on the port what only the key's holder may learn.
     *  The daemon opens its door before the control port binds, so its own callers never meet this. */
    private suspend fun atDoor(call: ApplicationCall): DesktopService? {
        val desktop = ports.desktop?.opened
        if (desktop == null) voice.refuse(call, HttpStatus.UNAUTHORIZED, NO_DOOR)
        return desktop
    }

    /** The daemon's door for `splice desktop`'s own routes, which the management key has already opened, or null with
     *  a 503 answered while the daemon has not opened it. */
    private suspend fun opened(call: ApplicationCall): DesktopService? {
        val desktop = ports.desktop?.opened
        if (desktop == null) JsonReply(HttpStatusCode.ServiceUnavailable, ControlBodies.errorJson(NOT_OPEN)).send(call)
        return desktop
    }
}

/** What `splice desktop` or `splice claude` says of the daemon's door. */
internal fun interface DoorState {
    suspend operator fun invoke(desktop: DesktopService): JsonObject
}

private val DESKTOP = DoorState { it.state() }
private val CLAUDE = DoorState { it.claudeState() }

/** One act of `splice desktop` on the daemon's door. */
internal fun interface DesktopDoing {
    suspend operator fun invoke(desktop: DesktopService): DesktopAct
}

// What the routes answer before the daemon has opened the door: it is still starting.
private const val NOT_OPEN = "splice desktop: the door opens once the daemon has finished starting"

// What a caller at a door that is not there is told, after the door's own prefix.
private const val NO_DOOR = "no door is open here; `splice desktop` says whether Desktop is on"

private const val STEER_POLL_MIN_MS = 50L
private const val STEER_POLL_MAX_MS = 30_000L
private const val STEER_POLL_DEFAULT_MS = 25_000L
private const val STEER_KEY_TARGET = "target"
private const val STEER_KEY_STATUS = "status"
private const val STEER_KEY_DELIVERY = "delivery"

private const val STEER_KEY_SESSION = "session"

private class SteerWire {
    fun ambiguous(result: SteerSubmission.Ambiguous) = JsonReply(
        HttpStatusCode.Conflict,
        buildJsonObject {
            put(STEER_KEY_STATUS, "ambiguous")
            put("id", result.id)
            put(STEER_KEY_TARGET, result.target)
            put("gateway", true)
        }.toString(),
    )

    fun intent(body: JsonObject?): SteerIntent? {
        if (body == null) return null
        val fields = setOf("gatewaySignature", STEER_KEY_SESSION, "priority", "gatewayTurn")
        if (body.keys.none { it in fields }) return null
        return SteerIntent(
            JsonScalars.str(body, STEER_KEY_SESSION).orEmpty(),
            JsonScalars.str(body, "priority").orEmpty(),
            JsonScalars.str(body, "gatewaySignature").orEmpty(),
            if ("gatewayTurn" in body) JsonScalars.str(body, "gatewayTurn").orEmpty() else null,
        )
    }

    fun owner(body: JsonObjectBuilder, gateway: Boolean, effect: String? = null) {
        if (effect != null) body.put("effect", effect)
        if (gateway) body.put("gateway", true)
    }
}
