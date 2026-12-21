// Control-plane routes for the Gateway console page, behind the management key:
//
//   GET   /api/gateway           live gateway overview, terminal/Desktop status, defaults, per-provider model catalog
//   PATCH /api/gateway/models    live per-provider model serving policy (`all` | `latest` | `none` + overrides)
//   POST  /api/gateway/refresh   re-query every provider's live model list now and republish
//   PATCH /api/gateway/defaults  terminal/Desktop starting models and live gateway reasoning/effort defaults
package splice.app.control.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.GatewayPorts
import splice.app.control.mount.ControlGuard
import splice.app.desktop.DaemonDesktop
import splice.app.desktop.DesktopService
import splice.core.config.PatchResult
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.desktop.setup.DesktopAct
import splice.models.catalog.GatewayModelPolicy
import splice.storage.config.ConfigService
import java.io.IOException

/** Source of the daemon's [DaemonDesktop], resolved per request (or injected in route tests). */
internal fun interface GatewayDesktopSource {
    operator fun invoke(): DaemonDesktop?
}

internal class GatewayMount(
    private val ports: GatewayPorts,
    private val guard: ControlGuard,
    private val config: ConfigService,
    private val desktopSource: GatewayDesktopSource = GatewayDesktopSource { ports.desktop },
) {
    private val json = SpliceJson.ignoreUnknown
    private val snapshot = GatewaySnapshot()
    private val parser = GatewayPatchParser()
    private val mutation = Mutex()
    private val refreshLock = Mutex()

    fun register(route: Route) {
        route.get("/api/gateway") { guard.guarded(call) { read(call) } }
        route.patch("/api/gateway/models") { guard.guarded(call) { patchModels(call) } }
        route.post("/api/gateway/refresh") {
            guard.guarded(call) {
                val (daemon, opened) = ready(call) ?: return@guarded
                val answer = refreshLock.withLock {
                    Cancellables.runCatchingCancellable {
                        daemon.refreshModels()
                        val fresh = snapshot.build(daemon, opened, config)
                        GatewayAnswer(HttpStatusCode.OK, JsonObject(fresh + ("refreshed" to JsonPrimitive(true))))
                    }.getOrElse { failure ->
                        val why = "gateway model refresh failed: ${SafeFailureText.render(failure)}"
                        GatewayAnswer(HttpStatusCode.InternalServerError, errorJson(why))
                    }
                }
                reply(call, answer.status, answer.body)
            }
        }
        route.patch("/api/gateway/defaults") { guard.guarded(call) { patchDefaults(call) } }
    }

    private suspend fun read(call: ApplicationCall) {
        val (daemon, opened) = ready(call) ?: return
        reply(call, HttpStatusCode.OK, snapshot.build(daemon, opened, config))
    }

    private suspend fun patchModels(call: ApplicationCall) {
        val (daemon, opened) = ready(call) ?: return
        val body = JsonScalars.objectOrNull(json, call.receiveText())
        val answer = if (body == null) {
            GatewayAnswer(HttpStatusCode.BadRequest, errorJson("expected a JSON object"))
        } else {
            applyModels(daemon, opened, body)
        }
        reply(call, answer.status, answer.body)
    }

    private suspend fun applyModels(
        daemon: DaemonDesktop,
        opened: DesktopService,
        body: JsonObject,
    ): GatewayAnswer = when (val parsed = parser.parseModels(body, opened)) {
        is ModelPatchResult.Invalid -> GatewayAnswer(HttpStatusCode.BadRequest, errorJson(parsed.reason))
        is ModelPatchResult.Valid -> {
            val writeError = persistModelChanges(daemon, parsed)
            if (writeError != null) {
                GatewayAnswer(HttpStatusCode.InternalServerError, errorJson(writeError))
            } else {
                daemon.publishAgain()
                val fresh = snapshot.build(daemon, opened, config)
                GatewayAnswer(HttpStatusCode.OK, JsonObject(fresh + ("applied" to JsonPrimitive(true))))
            }
        }
    }

    private suspend fun persistModelChanges(daemon: DaemonDesktop, changes: ModelPatchResult.Valid): String? =
        mutation.withLock {
            try {
                daemon.modelPolicies.update { current ->
                    var next = if (changes.resetAll) GatewayModelPolicy() else current
                    changes.updates.forEach { (provider, policy) -> next = next.withProvider(provider, policy) }
                    next
                }
                null
            } catch (failure: IOException) {
                "gateway model policy could not be saved: ${SafeFailureText.render(failure)}"
            }
        }

    private suspend fun patchDefaults(call: ApplicationCall) {
        val (daemon, opened) = ready(call) ?: return
        val body = JsonScalars.objectOrNull(json, call.receiveText())
        val answer = when {
            body == null -> GatewayAnswer(HttpStatusCode.BadRequest, errorJson("expected a JSON object"))
            body.isEmpty() -> GatewayAnswer(HttpStatusCode.BadRequest, errorJson("no gateway defaults provided"))
            else -> applyDefaults(daemon, opened, body)
        }
        reply(call, answer.status, answer.body)
    }

    private suspend fun applyDefaults(
        daemon: DaemonDesktop,
        opened: DesktopService,
        body: JsonObject,
    ): GatewayAnswer = when (val parsed = parser.parseDefaults(body)) {
        is DefaultsParse.Invalid -> GatewayAnswer(HttpStatusCode.BadRequest, errorJson(parsed.reason))
        is DefaultsParse.Valid -> executeDefaults(daemon, opened, parsed)
    }

    private suspend fun executeDefaults(
        daemon: DaemonDesktop,
        opened: DesktopService,
        valid: DefaultsParse.Valid,
    ): GatewayAnswer {
        val knobPatch = applyKnobs(valid.knobs)
        val rejection = rejectedAnswer(knobPatch) ?: applyStartingModels(opened, valid)
        if (rejection != null) return rejection
        val fresh = snapshot.build(daemon, opened, config)
        val extras = mutableMapOf<String, JsonElement>(
            "applied" to JsonPrimitive(true),
            "restart_required" to JsonArray(knobPatch?.restartRequired.orEmpty().map(::JsonPrimitive)),
        )
        knobPatch?.notPersisted?.let { extras["not_persisted"] = JsonPrimitive(it) }
        return GatewayAnswer(HttpStatusCode.OK, JsonObject(fresh + extras))
    }

    private fun rejectedAnswer(knobPatch: PatchResult?): GatewayAnswer? {
        if (knobPatch == null || knobPatch.rejected.isEmpty()) return null
        val rejected = JsonObject(knobPatch.rejected.mapValues { JsonPrimitive(it.value) })
        val payload = JsonObject(errorJson("one or more gateway defaults were rejected") + ("rejected" to rejected))
        return GatewayAnswer(HttpStatusCode.BadRequest, payload)
    }

    private suspend fun applyStartingModels(opened: DesktopService, valid: DefaultsParse.Valid): GatewayAnswer? {
        val terminalRefusal = if (valid.hasTerminalModel) {
            opened.claude.setDefaultModel(valid.terminalModel) as? DesktopAct.Refused
        } else {
            null
        }
        val desktopRefusal = if (terminalRefusal == null && valid.hasDesktopModel) {
            opened.switch.setDefaultModel(valid.desktopModel) as? DesktopAct.Refused
        } else {
            null
        }
        val refused = terminalRefusal ?: desktopRefusal
        return refused?.let { GatewayAnswer(HttpStatusCode.fromValue(it.status), errorJson(it.why)) }
    }

    private fun applyKnobs(knobs: Map<String, KnobInput>): PatchResult? =
        if (knobs.isEmpty()) {
            null
        } else {
            val raw = LinkedHashMap<String, Any?>()
            knobs.forEach { (key, input) ->
                raw[key] = when (input) {
                    KnobInput.Clear -> null
                    is KnobInput.Text -> input.value
                    is KnobInput.Flag -> input.value
                }
            }
            config.patch(raw)
        }

    private suspend fun ready(call: ApplicationCall): Pair<DaemonDesktop, DesktopService>? {
        val daemon = desktopSource()
        val opened = daemon?.opened
        if (daemon == null || opened == null) {
            reply(call, HttpStatusCode.ServiceUnavailable, errorJson(GATEWAY_NOT_READY))
            return null
        }
        return daemon to opened
    }

    private fun errorJson(message: String): JsonObject = buildJsonObject { put("error", message) }

    private suspend fun reply(call: ApplicationCall, status: HttpStatusCode, body: JsonObject) {
        call.response.headers.append("Cache-Control", "no-store")
        call.respondText(body.toString(), ContentType.Application.Json, status)
    }
}

private data class GatewayAnswer(val status: HttpStatusCode, val body: JsonObject)

private const val GATEWAY_NOT_READY = "splice gateway: the door opens once the daemon's providers are up"
