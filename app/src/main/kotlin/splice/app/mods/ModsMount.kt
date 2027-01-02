package splice.app.mods

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.ModeMountPorts
import splice.app.control.api.ControlBodies
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.core.util.SafeFailureText
import splice.http.JsonReply
import splice.modeshost.ExtensionCatalog
import splice.mods.ModRequests
import splice.mods.ModRows
import splice.mods.command.MOD_CATALOG_PATH
import splice.mods.install.InstalledMods
import splice.mods.install.ModRefusal
import splice.mods.ui.ModApp
import splice.mods.ui.ModRowNotices
import splice.mods.ui.ModUiRequests
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException

internal class ModsMount(
    private val ports: ModeMountPorts,
    private val guard: ControlGuard,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    fun register(route: Route) {
        ModHandoverMount(ports, guard).register(route)
        route.route(MOD_CATALOG_PATH) {
            get { guard.guarded(call) { serve(call) { catalog(call, it, null) } } }
            get("/ui/revision") { guard.guarded(call) { revision(call) } }
            get("/{name}") { guard.guarded(call) { serve(call) { catalog(call, it, call.parameters["name"]) } } }
            post("/{name}/render") { guard.guarded(call) { serve(call) { answer(call, ui(call).render(call)) } } }
            post("/{name}/action") { guard.guarded(call) { serve(call) { answer(call, ui(call).action(call)) } } }
            post("/{name}/command") { guard.guarded(call) { serve(call) { answer(call, ui(call).command(call)) } } }
            post { guard.guarded(call, Door.MANAGEMENT_KEY) { serve(call) { install(call, it) } } }
            put("/{name}") { guard.guarded(call, Door.MANAGEMENT_KEY) { serve(call) { switch(call, it) } } }
            delete("/{name}") { guard.guarded(call, Door.MANAGEMENT_KEY) { serve(call) { remove(call, it) } } }
            route("/{name}/request-tags/{pid}") {
                post { guard.guarded(call, Door.MANAGEMENT_KEY) { serve(call) { arm(call) } } }
                delete { guard.guarded(call, Door.MANAGEMENT_KEY) { serve(call) { disarm(call) } } }
            }
        }
    }

    private fun launcher(call: ApplicationCall): Long = call.parameters["pid"]?.toLongOrNull()?.takeIf { it > 0 }
        ?: throw ModRefusal("name the launcher process id")

    private suspend fun arm(call: ApplicationCall) {
        val events = ports.modRunner?.events ?: throw ModRefusal("no mod runner")
        events.arm(call.parameters["name"].orEmpty(), launcher(call), ModRequests.annotations(call))
        answer(call, buildJsonObject { put("armed", true) })
    }

    private suspend fun disarm(call: ApplicationCall) {
        val events = ports.modRunner?.events ?: throw ModRefusal("no mod runner")
        events.disable(launcher(call), call.parameters["name"].orEmpty())
        answer(call, buildJsonObject { put("armed", false) })
    }

    private suspend fun catalog(call: ApplicationCall, mods: InstalledMods, name: String?) {
        val rows = ModRows(mods)
        val body = if (name == null) {
            rows.all()
        } else {
            val mod = mods.find(name) ?: throw ModRefusal("no installed mod named $name", ModRefusal.Kind.MISSING)
            rows.row(mod)
        }
        val noted = ModRowNotices.catalog(call, ports.modRunner?.revision, body)
        // One catalog: the whole list goes on with the modes, the served projects' archives and the capabilities.
        answer(call, if (name == null) ExtensionCatalog(ports.modes, ports.declaredExtensions).all(noted) else noted)
    }

    private suspend fun revision(call: ApplicationCall) {
        val runner = ports.modRunner ?: return error(call, HttpStatusCode.ServiceUnavailable, "no mod runner")
        answer(call, buildJsonObject { put("revision", runner.revision) })
    }

    private fun ui(call: ApplicationCall): ModUiRequests {
        val name = call.parameters["name"].orEmpty()
        val mod = ports.modRunner?.surfaces()?.find { it.name == name }
            ?: throw ModRefusal("no serving mod named $name", ModRefusal.Kind.MISSING)
        return ModUiRequests(ModApp(mod), guard.managementOwner(call))
    }

    private suspend fun install(call: ApplicationCall, mods: InstalledMods) {
        val mod = mods.install(ModRequests.install(call))
        mods.runtime.changed(mod.name)
        mods.runtime.settled(mod.name)
        answer(call, ModRows(mods).row(mod), HttpStatusCode.Created)
    }

    private suspend fun switch(call: ApplicationCall, mods: InstalledMods) {
        val name = call.parameters["name"].orEmpty()
        val asked = ModRequests.switch(call)
        // A grant alone to a mod that is on opens what it asked for where it runs; anything else starts it again.
        val running = asked.grant.isNotEmpty() && !asked.accept && mods.find(name)?.enabled == true
        val switched = if (running) null else mods.switch(name, asked)
        val mod = switched?.takeIf { asked.grant.isEmpty() } ?: mods.grant(name, asked.grant)
        if (running) {
            mods.runtime.granted(name)
        } else {
            mods.runtime.changed(name)
            mods.runtime.settled(name)
        }
        answer(call, ModRows(mods).row(mod))
    }

    private suspend fun remove(call: ApplicationCall, mods: InstalledMods) {
        val mod = mods.remove(call.parameters["name"].orEmpty())
        mods.runtime.changed(mod.name)
        mods.runtime.settled(mod.name)
        answer(
            call,
            buildJsonObject {
                put("name", mod.name)
                put("linked", mod.linked)
            },
        )
    }

    private suspend inline fun serve(call: ApplicationCall, crossinline action: suspend (InstalledMods) -> Unit) {
        val mods = ports.mods
        if (mods == null) {
            error(call, HttpStatusCode.ServiceUnavailable, "this daemon has not loaded its mods")
            return
        }
        withContext(io) {
            try {
                action(mods)
            } catch (refused: ModRefusal) {
                // SAFE-RENDER-EXEMPT[2026-12-29]: a ModRefusal holds splice's own words, written to be shown.
                error(call, status(refused.kind), refused.message.orEmpty())
            } catch (failure: IOException) {
                error(
                    call,
                    HttpStatusCode.InternalServerError,
                    "could not update mods: ${SafeFailureText.render(failure)}",
                )
            }
        }
    }

    private fun status(kind: ModRefusal.Kind): HttpStatusCode = when (kind) {
        ModRefusal.Kind.INPUT -> HttpStatusCode.BadRequest
        ModRefusal.Kind.MISSING -> HttpStatusCode.NotFound
        ModRefusal.Kind.CONFLICT -> HttpStatusCode.Conflict
    }

    private suspend fun answer(call: ApplicationCall, body: JsonObject, status: HttpStatusCode = HttpStatusCode.OK) =
        JsonReply(status, body.toString()).send(call)

    private suspend fun error(call: ApplicationCall, status: HttpStatusCode, message: String) =
        JsonReply(status, ControlBodies.errorJson(message)).send(call)
}
